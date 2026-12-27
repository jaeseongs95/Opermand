package io.github.jaeseongs95.opermand.ssh.platform;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;


import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Makes the Windows PowerShell command line of a command and cleans the standard error that comes back (2.x windows-command.mjs and the presentStderr of
 * execution-supervisor.mjs).
 *
 * <p>Why this class exists: the command a user submits runs on the target, a Windows machine without a JVM, and the OpenSSH server there gives it to a shell whose
 * quoting rules differ from a POSIX shell. The command and its wrapper are therefore a product feature that Java cannot replace. The sentences are data that this
 * server sends to the target; the server starts no process for them (docs/external-programs).
 *
 * <p>Two ways to a command line, both a single {@code powershell.exe ... -EncodedCommand <base64 of UTF-16LE>} line of at most 8000 characters, the limit of the
 * Windows shell for a command line:
 * <ul>
 *   <li>{@link #prepare}: the user's command. The line carries the direct command receiver (no gzip stub); the optional working directory bytes followed by the
 *       command bytes travel as the standard input frame. The receiver reads the frame through the end, checks its length and SHA-256, rejects leading BOMs, and
 *       compiles the command only then. The digest binds the transport bytes. It is not a safety or an authority proof.</li>
 *   <li>{@link #wrap}: a sentence the portal itself fixed (a read-only query). The sentence is part of the line and nothing is sent as input.</li>
 * </ul>
 * The class holds no state that changes, so one instance serves every thread.
 */
public final class WindowsCommandWrapper {

    /** The longest command line, in characters, the Windows shell takes (2.x windows-command.mjs:22). */
    private static final int MAX_COMMAND_LINE_CHARS = 8000;
    private static final String COMMAND_LINE_PREFIX = "powershell.exe -NoLogo -NoProfile -NonInteractive -WindowStyle Hidden -InputFormat Text -OutputFormat Text -EncodedCommand ";
    private static final Pattern EXECUTION_TAG_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{8,128}");
    /** Max length matches UTF-16LE Base64 of the 3-char-aligned 128-char tag assignment (147 chars -> 294 bytes -> 392 Base64 chars). */
    private static final Pattern BASE64_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_+./=-]{8,392}");
    private static final String UTILITY_MODULE = "Microsoft.PowerShell.Utility";
    private static final String MANAGEMENT_MODULE = "Microsoft.PowerShell.Management";
    private static final String GET_DATE = UTILITY_MODULE + "\\Get-Date";
    private static final String GET_LOCATION = MANAGEMENT_MODULE + "\\Get-Location";

    private static final String CLIXML_MARK = "#< CLIXML";
    private static final String OBJS_OPEN = "<Objs";
    private static final String OBJS_CLOSE = "</Objs>";
    private static final String OBJ_OPEN = "<Obj";
    private static final String OBJ_CLOSE = "</Obj>";
    private static final String STRING_OPEN = "<S";
    private static final String STRING_CLOSE = "</S>";

    private final RemoteScripts scripts;
    /** The digest of the command bytes is part of the receiver. The constructor the callers use takes the scripts only, so the SHA-256 of the domain is used directly. */
    private final Digester digester = new Sha256Digester();

    public WindowsCommandWrapper(RemoteScripts scripts) {
        this.scripts = Objects.requireNonNull(scripts, "scripts");
    }

    /**
     * The command line and the input of a user command (2.x prepareWindowsCommand).
     *
     * @param command the command, sent unchanged as the UTF-8 bytes of the standard input
     * @param workdir where the command starts; a directory must be a {@link WindowsRemotePath} of at most 512 UTF-8 bytes
     * @return the line, the input and the kind {@link CommandKind#COMMAND}
     * @throws IllegalArgumentException when the directory is not a Windows path
     * @throws RequestRefusedException {@link RequestErrorCode#INVALID_OPERATION_INPUT} when the directory is longer than 512 UTF-8 bytes;
     *     {@link TransferErrorCode#WINDOWS_COMMAND_TOO_LARGE} when the line would be longer than 8000 characters
     */
    public PreparedCommand prepare(CommandText command, WorkingDirectory workdir) {
        return prepareInternal(command, workdir, null);
    }

    /**
     * Tagged variant of {@link #prepare(CommandText, WorkingDirectory)} whose encoded command line begins with a
     * fixed 6-byte-aligned base64 token encoding {@code executionTag}, enabling deterministic {@code Win32_Process}
     * process-tree termination on cancel.
     */
    public PreparedCommand prepare(CommandText command, WorkingDirectory workdir, String executionTag) {
        if (executionTag == null || executionTag.isBlank()) {
            return prepareInternal(command, workdir, null);
        }
        if (!EXECUTION_TAG_PATTERN.matcher(executionTag).matches()) {
            throw new IllegalArgumentException("Invalid Windows execution tag");
        }
        return prepareInternal(command, workdir, executionTag);
    }

    private PreparedCommand prepareInternal(CommandText command, WorkingDirectory workdir, String executionTag) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(workdir, "workdir");
        byte[] cmdBytes = command.value().getBytes(StandardCharsets.UTF_8);
        byte[] workdirBytes = workdirBytes(workdir);
        byte[] stdinFrame = workdirBytes.length == 0 ? cmdBytes : concat(workdirBytes, cmdBytes);
        String errorReport = scripts.line(RemoteScript.WINDOWS_ERROR_REPORT);
        String receiver = scripts.fill(RemoteScript.WINDOWS_COMMAND_RECEIVER, Map.of(
            "STDIN_READER", scripts.line(RemoteScript.WINDOWS_STDIN_READER),
            "BUFFER_LENGTH", Integer.toString(stdinFrame.length + 1),
            "BYTE_COUNT", Integer.toString(stdinFrame.length),
            "WORKDIR_BYTES", Integer.toString(workdirBytes.length),
            "SHA256", digester.digest(stdinFrame).hex(),
            "PRELUDE", preparePrelude(command.value(), workdirBytes.length > 0),
            "ERROR_REPORT", errorReport));
        if (executionTag != null) {
            receiver = alignedTagAssignment(executionTag) + receiver;
        }
        return new PreparedCommand(encodedCommandLine(receiver), new StdinBytes(stdinFrame), CommandKind.COMMAND);
    }

    /**
     * Builds the deterministic remote process-tree termination command ({@code System32\taskkill.exe /PID ... /T /F}) for any
     * Windows {@code Win32_Process} whose command line contains {@code matchToken}, excluding the cleanup host {@code $PID}.
     * Exit code {@code 0} means every matching tree was terminated or already exited ({@code 128}); {@code 3} means no
     * matching process remained running; {@code 1} means at least one {@code taskkill.exe} call failed.
     */
    public PreparedCommand processTreeKillCommand(String matchToken) {
        Objects.requireNonNull(matchToken, "matchToken");
        if (!BASE64_TOKEN_PATTERN.matcher(matchToken).matches()) {
            throw new IllegalArgumentException("Invalid Windows process match token");
        }
        String script = "$tok='" + matchToken + "';$killed=0;$failed=0;"
            + "if([string]::IsNullOrWhiteSpace($env:SystemRoot)){exit 1};"
            + "$tk=[IO.Path]::Combine($env:SystemRoot,'System32','taskkill.exe');"
            + "foreach($p in (Get-WmiObject Win32_Process)){"
            + "if($p.ProcessId -ne $PID -and $p.CommandLine -and $p.CommandLine.IndexOf($tok,[StringComparison]::Ordinal) -ge 0){"
            + "$prevEap=$ErrorActionPreference;$ErrorActionPreference='Continue';"
            + "try{& $tk /PID $p.ProcessId /T /F *> $null;$rc=$LASTEXITCODE}finally{$ErrorActionPreference=$prevEap};"
            + "if($rc -eq 0 -or $rc -eq 128){$killed++}else{$failed=1}}};"
            + "if($failed -ne 0){exit 1};if($killed -eq 0){exit 3};exit 0";
        return wrap(script);
    }

    /** Returns the process match token embedded in {@code prepared} for {@code executionTag}, or {@code null} when untagged. */
    String matchTokenIfTagged(PreparedCommand prepared, String executionTag) {
        if (prepared == null || executionTag == null || !EXECUTION_TAG_PATTERN.matcher(executionTag).matches()) {
            return null;
        }
        String base64Token = Base64.getEncoder().encodeToString(alignedTagAssignment(executionTag).getBytes(StandardCharsets.UTF_16LE));
        if (prepared.commandLine().contains(base64Token)) {
            return base64Token;
        }
        if (prepared.commandLine().contains(executionTag)) {
            return executionTag;
        }
        return null;
    }

    private static String alignedTagAssignment(String executionTag) {
        String base = "$__opermandTag='" + executionTag + "';";
        int remainder = base.length() % 3;
        if (remainder == 0) {
            return base;
        }
        return base + " ".repeat(3 - remainder);
    }

    /**
     * The command line of a sentence the portal fixed (2.x wrapWindowsCommand). The sentence has no user input; it is checked like a command all the same, so a
     * hidden character cannot get in.
     *
     * @param script the PowerShell sentence
     * @return the line, no input, the kind {@link CommandKind#COMMAND}
     * @throws IllegalArgumentException when the sentence is not a valid command text
     * @throws RequestRefusedException {@link TransferErrorCode#WINDOWS_COMMAND_TOO_LARGE} when the line would be longer than 8000 characters
     */
    public PreparedCommand wrap(String script) {
        CommandText command = new CommandText(script);
        String wrapped = scripts.fill(RemoteScript.WINDOWS_WRAPPED_COMMAND, Map.of(
            "PRELUDE", modulePrelude(command.value()),
            "COMMAND", command.value(),
            "ERROR_REPORT", scripts.line(RemoteScript.WINDOWS_ERROR_REPORT)));
        return new PreparedCommand(encodedCommandLine(wrapped), StdinBytes.none(), CommandKind.COMMAND);
    }

    /**
     * The standard error as it is shown: the progress records of PowerShell are taken out of a CLIXML block (2.x presentStderr). Only the progress records go. Every
     * other record stays as it is, and a block with progress only becomes an empty text. The CLIXML is never parsed as a document. The caller keeps the original
     * standard error; this text is for display only.
     */
    public String presentStderr(String stderr) {
        Objects.requireNonNull(stderr, "stderr");
        int firstMark = stderr.indexOf(CLIXML_MARK);
        if (firstMark < 0) {
            return stderr;
        }
        int len = stderr.length();
        StringBuilder out = null;
        int copyStart = 0;
        int pos = firstMark;
        while (pos < len) {
            int mark = stderr.indexOf(CLIXML_MARK, pos);
            if (mark < 0) {
                break;
            }
            int afterMark = mark + CLIXML_MARK.length();
            int objsStart;
            if (afterMark < len && stderr.charAt(afterMark) == '\n') {
                objsStart = afterMark + 1;
            } else if (afterMark + 1 < len && stderr.charAt(afterMark) == '\r' && stderr.charAt(afterMark + 1) == '\n') {
                objsStart = afterMark + 2;
            } else {
                pos = afterMark;
                continue;
            }
            if (lacksObjectsOpenTag(stderr, objsStart)) {
                pos = afterMark;
                continue;
            }
            int openEnd = stderr.indexOf('>', objsStart + OBJS_OPEN.length());
            if (openEnd < 0) {
                break;
            }
            int closeIdx = stderr.indexOf(OBJS_CLOSE, openEnd + 1);
            if (closeIdx < 0) {
                break;
            }
            int blockEnd = closeIdx + OBJS_CLOSE.length();
            if (out == null) {
                out = new StringBuilder(len);
            }
            out.append(stderr, copyStart, mark);
            String block = stderr.substring(objsStart, blockEnd);
            String withoutProgress = stripProgressElements(stripProgressElements(block, OBJ_OPEN, OBJ_CLOSE), STRING_OPEN, STRING_CLOSE);
            if (!isEmptyObjects(withoutProgress)) {
                out.append(CLIXML_MARK).append('\n').append(withoutProgress);
            }
            copyStart = blockEnd;
            pos = blockEnd;
        }
        if (out == null) {
            return stderr;
        }
        return out.append(stderr, copyStart, len).toString();
    }

    private static String stripProgressElements(String xml, String openTag, String closeTag) {
        int len = xml.length();
        int pos = 0;
        int copyStart = 0;
        StringBuilder out = null;
        while (pos < len) {
            int openIdx = xml.indexOf(openTag, pos);
            if (openIdx < 0) {
                break;
            }
            int afterTag = openIdx + openTag.length();
            if (afterTag < len && isWordChar(xml.charAt(afterTag))) {
                pos = afterTag;
                continue;
            }
            int openEnd = xml.indexOf('>', afterTag);
            if (openEnd < 0) {
                break;
            }
            if (!hasProgressStreamAttr(xml, afterTag, openEnd)) {
                pos = openEnd + 1;
                continue;
            }
            int closeIdx = xml.indexOf(closeTag, openEnd + 1);
            if (closeIdx < 0) {
                break;
            }
            if (out == null) {
                out = new StringBuilder(len);
            }
            out.append(xml, copyStart, openIdx);
            copyStart = closeIdx + closeTag.length();
            pos = copyStart;
        }
        if (out == null) {
            return xml;
        }
        return out.append(xml, copyStart, len).toString();
    }

    private static boolean lacksObjectsOpenTag(String text, int offset) {
        if (!text.startsWith(OBJS_OPEN, offset)) {
            return true;
        }
        int after = offset + OBJS_OPEN.length();
        return after < text.length() && isWordChar(text.charAt(after));
    }

    private static boolean hasProgressStreamAttr(String xml, int start, int end) {
        // Matches attribute S="progress" or S='progress' on a word boundary within [start, end).
        int limit = end - 12;
        for (int i = start; i <= limit; i++) {
            if (xml.charAt(i) == 'S'
                && i > start
                && !isWordChar(xml.charAt(i - 1))
                && xml.charAt(i + 1) == '='
                && isQuote(xml.charAt(i + 2))
                && xml.regionMatches(i + 3, "progress", 0, 8)
                && xml.charAt(i + 11) == xml.charAt(i + 2)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmptyObjects(String xml) {
        if (lacksObjectsOpenTag(xml, 0) || !xml.endsWith(OBJS_CLOSE)) {
            return false;
        }
        int openEnd = xml.indexOf('>', OBJS_OPEN.length());
        int closeStart = xml.length() - OBJS_CLOSE.length();
        if (openEnd < 0 || openEnd >= closeStart) {
            return false;
        }
        for (int i = openEnd + 1; i < closeStart; i++) {
            if (!isJsWhitespace(xml.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isWordChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    private static boolean isQuote(char c) {
        return c == '"' || c == '\'';
    }

    private static boolean isJsWhitespace(char c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' '
            || c == '\u00a0' || c == '\u1680'
            || (c >= '\u2000' && c <= '\u200a')
            || c == '\u2028' || c == '\u2029' || c == '\u202f' || c == '\u205f'
            || c == '\u3000' || c == '\ufeff';
    }

    /** The UTF-8 bytes of the working directory prefix carried on stdin; empty for the directory the login gives. */
    private static byte[] workdirBytes(WorkingDirectory workdir) {
        return switch (workdir) {
            case WorkingDirectory.Default() -> new byte[0];
            case WorkingDirectory.DriveRoot(WindowsDirectory root) -> checkedWorkdirBytes(root.value());
            case WorkingDirectory.At(RemotePath directory) -> {
                if (!(directory instanceof WindowsRemotePath(String value))) {
                    throw new IllegalArgumentException("A Windows target takes a Windows path");
                }
                yield checkedWorkdirBytes(value);
            }
        };
    }

    private static byte[] checkedWorkdirBytes(String path) {
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WindowsDirectory.MAX_BYTES) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return bytes;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] combined = new byte[first.length + second.length];
        System.arraycopy(first, 0, combined, 0, first.length);
        System.arraycopy(second, 0, combined, first.length, second.length);
        return combined;
    }

    private String preparePrelude(String command, boolean hasWorkdir) {
        if (!hasWorkdir) {
            return modulePrelude(command);
        }
        String name = new Utf8Text(command).trimmed().value();
        if (GET_LOCATION.equalsIgnoreCase(name)) {
            return scripts.fill(RemoteScript.WINDOWS_WORKDIR, Map.of("IMPORT_MANAGEMENT", importModule(MANAGEMENT_MODULE, true)));
        }
        String workdirPart = scripts.fill(RemoteScript.WINDOWS_WORKDIR, Map.of("IMPORT_MANAGEMENT", importModule(MANAGEMENT_MODULE, false)));
        return GET_DATE.equalsIgnoreCase(name) ? workdirPart + importModule(UTILITY_MODULE, true) : workdirPart;
    }

    /**
     * For the two read-only queries of the portal (a module-qualified Get-Date or Get-Location) the module is loaded from the PowerShell installation first, with the
     * autoloading off, because a qualified name would still autoload through the user's module path. Any other command gets nothing.
     */
    private String modulePrelude(String command) {
        String name = new Utf8Text(command).trimmed().value();
        if (GET_DATE.equalsIgnoreCase(name)) {
            return importModule(UTILITY_MODULE, true);
        }
        return GET_LOCATION.equalsIgnoreCase(name) ? importModule(MANAGEMENT_MODULE, true) : "";
    }

    private String importModule(String module, boolean autoloadOff) {
        String autoload = autoloadOff ? scripts.line(RemoteScript.WINDOWS_AUTOLOAD_OFF) : "";
        return autoload + scripts.fill(RemoteScript.WINDOWS_IMPORT_MODULE, Map.of("MODULE", module));
    }

    private static String encodedCommandLine(String script) {
        String line = COMMAND_LINE_PREFIX + Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        if (line.length() > MAX_COMMAND_LINE_CHARS) {
            // The line is refused before it is sent, so nothing was attempted on the target; the default of a TransferErrorCode says UNKNOWN.
            throw new RequestRefusedException(TransferErrorCode.WINDOWS_COMMAND_TOO_LARGE, false, ExecutionAttempt.NOT_ATTEMPTED);
        }
        return line;
    }
}
