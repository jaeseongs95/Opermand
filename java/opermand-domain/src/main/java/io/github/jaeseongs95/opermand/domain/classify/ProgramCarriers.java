package io.github.jaeseongs95.opermand.domain.classify;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds the program that an interpreter is given on a command line and judges whether the classifier can read it (vendor policy/classifier.js:1633-1910 and
 * 1972-1995, rules CL-I03 to CL-I09). A program is given after a flag ({@code sh -c 'ls'}), attached to it ({@code -c'ls'}), in a bundle of short flags
 * ({@code -xc}), as an operand ({@code deno eval 'ls'}) or on standard input ({@code echo ls | sh}).
 */
final class ProgramCarriers {

    /** Where a program was found: its text, the flag of the interpreter that introduced it and the index of the word that holds it. */
    record ProgramRef(String program, String flag, int index) {
    }

    /** The words that name standard input as the program source (CL-I08). */
    private static final Set<String> STDIN_PATHS = Set.of("-", "/dev/stdin", "/dev/fd/0", "/proc/self/fd/0");

    private static final List<String> POWERSHELL_VALUE_FLAG_CANONICALS = List.of(
        "executionpolicy", "windowstyle", "inputformat", "outputformat",
        "configurationname", "configurationfile", "workingdirectory",
        "version", "settingsfile", "custompipename", "encodedarguments", "psconsolefile"
    );

    private static final Set<String> POWERSHELL_VALUE_FLAG_ALIASES = Set.of(
        "ep", "w", "if", "of", "wd", "v", "ea"
    );

    /** {@code /^[-/][A-Za-z]{2,3}$/}: a bundle of two or three short flags such as {@code -xc} or {@code -enc} (CL-I04). */
    private static final Pattern FLAG_CLUSTER = Pattern.compile("-[A-Za-z]{2,3}");

    private final ShellText text;
    private final CommandTokenizer tokenizer;
    private final LaunchPrefixes prefixes;
    private final ReaderTable readers;

    ProgramCarriers(ShellText text, CommandTokenizer tokenizer, LaunchPrefixes prefixes, ReaderTable readers) {
        this.text = text;
        this.tokenizer = tokenizer;
        this.prefixes = prefixes;
        this.readers = readers;
    }

    /** True when the segment's program is an allow-listed reader: what follows it is data, no program hides in it (CL-N04). */
    boolean operandsAreData(List<String> words) {
        int index = prefixes.effectiveCommandIndex(words);
        if (index == -1) {
            return false;
        }
        return readers.isReader(text.stripPath(text.unquote(words.get(index))));
    }

    /**
     * True when the command gives an interpreter whose language the classifier cannot read a program (CL-I03): a segment after a pipe that reads its program from
     * standard input, or an unreadable interpreter with a program flag anywhere in a segment whose program is not a reader.
     */
    boolean hasUnreadableProgram(String command, Dialect dialect) {
        for (Segment segment : tokenizer.segments(command, dialect)) {
            List<String> words = segment.words();
            if (segment.followsPipe() && readsProgramFromStdin(words)) {
                return true;
            }
            if (operandsAreData(words)) {
                continue;
            }
            for (int j = 0; j < words.size(); j++) {
                Optional<Interpreter> resolved = Interpreter.resolve(text.stripPath(text.unquote(words.get(j))));
                if (resolved.isEmpty()) {
                    continue;
                }
                Interpreter spec = resolved.orElseThrow();
                if (spec.isReadable()) {
                    continue;
                }
                boolean caseInsensitive = spec.isCaseInsensitive();
                if (isFlagValue(words, j, spec.programBearingWords(), caseInsensitive)) {
                    continue;
                }
                if (programAfterFlag(words, segment.rawWords(), j, spec.programBearingWords(), caseInsensitive, caseInsensitive).isPresent()) {
                    return true;
                }
                if (caseInsensitive && positionalPowerShellProgram(words, j).isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True when the word before {@code index} is a program flag of a non-interpreter command: this word is then its value, not an interpreter ({@code grep -e perl}) (CL-I06). */
    boolean isFlagValue(List<String> words, int index, List<String> flags, boolean caseInsensitive) {
        if (index == 0) {
            return false;
        }
        if (index >= 2 && Interpreter.resolve(text.stripPath(text.unquote(words.get(index - 2)))).isPresent()) {
            return false;
        }
        String previous = words.get(index - 1);
        if (!(previous.length() > 1 && previous.startsWith("-"))) {
            return false;
        }
        for (String flag : flags) {
            if (sameFlag(previous, flag, caseInsensitive)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The program that the interpreter at {@code from} is given, scanning the words after it (CL-I04). Empty when the next word after a flag is missing, or when
     * an unknown word comes before any flag (a script name: {@code python3 script.py -c evil} has no program, {@code -c} belongs to the script). With
     * {@code tolerateUnknownWordsAtHead} the interpreter that is the segment's program also skips words it does not know (PowerShell options with a value).
     */
    Optional<ProgramRef> programAfterFlag(List<String> words, int from, List<String> flags, boolean caseInsensitive, boolean tolerateUnknownWordsAtHead) {
        return programAfterFlag(words, words, from, flags, caseInsensitive, tolerateUnknownWordsAtHead);
    }

    Optional<ProgramRef> programAfterFlag(List<String> words, List<String> rawWords, int from, List<String> flags, boolean caseInsensitive, boolean tolerateUnknownWordsAtHead) {
        boolean tolerateUnknownWords = tolerateUnknownWordsAtHead && (caseInsensitive || from == prefixes.effectiveCommandIndex(words));
        for (int j = from + 1; j < words.size(); j++) {
            String word = words.get(j);
            String rawWord = j < rawWords.size() ? rawWords.get(j) : word;
            String exact = firstSameFlag(word, flags, caseInsensitive);
            if (exact != null) {
                int k = j + 1;
                if (!exact.startsWith("-")) {
                    while (k < words.size() && skippableBetweenFlags(words.get(k), caseInsensitive)) {
                        k++;
                    }
                }
                return k < words.size() ? Optional.of(new ProgramRef(words.get(k), exact, k)) : Optional.empty();
            }
            AttachedMatch attached = firstAttachedFlag(word, flags, caseInsensitive);
            if (attached == null && caseInsensitive && !rawWord.equals(word)) {
                attached = attachedRawQuotedPowerShellFlag(rawWord, word);
            }
            if (attached != null) {
                String rest = attached.rest();
                if (hasAttachedValueDelimiter(rest, caseInsensitive)) {
                    String value = (rest.startsWith("=") || rest.startsWith(":")) ? rest.substring(1) : rest;
                    return Optional.of(new ProgramRef(value, attached.flag(), j));
                }
                return nextWordAsProgram(words, j, attached.flag());
            }
            String clusterFlag = clusterCarriesFlag(word, flags, caseInsensitive);
            if (clusterFlag != null) {
                return nextWordAsProgram(words, j, clusterFlag);
            }
            if (!skippableBetweenFlags(word, caseInsensitive) && !tolerateUnknownWords) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Windows PowerShell 5.1 treats a trailing positional operand (without {@code -File}) as a {@code -Command} body.
     * Skips known switch options and value-taking options (with either {@code -} or {@code /} prefix).
     */
    Optional<ProgramRef> positionalPowerShellProgram(List<String> words, int from) {
        for (int j = from + 1; j < words.size(); j++) {
            String word = words.get(j);
            if (word.isEmpty()) {
                continue;
            }
            if (isFlagPrefix(word.charAt(0), true) && word.length() > 1) {
                int split = findAttachedSplitIndex(word);
                String name = (split > 0 ? word.substring(1, split) : word.substring(1)).toLowerCase(Locale.ROOT);
                if (isPowerShellFileFlag(name)) {
                    String fileArg = extractPowerShellFileArg(words, j, split);
                    if (fileArg == null || STDIN_PATHS.contains(fileArg)) {
                        int refIndex = split > 0 ? j : Math.min(j + 1, words.size() - 1);
                        return Optional.of(new ProgramRef(fileArg == null ? "-" : fileArg, "-File", refIndex));
                    }
                    return Optional.empty();
                }
                if (split < 0 && isPowerShellValueFlag(name)) {
                    j++;
                }
                continue;
            }
            String joined = String.join(" ", words.subList(j, words.size()));
            return Optional.of(new ProgramRef(joined, "-Command", j));
        }
        return Optional.empty();
    }

    /**
     * True when the segment's program is an interpreter that reads its program from standard input: no program flag, no script word, or {@code -s}, {@code -}, a
     * standard input path ({@code readsProgramFromStdin}, CL-I08).
     */
    boolean readsProgramFromStdin(List<String> words) {
        int index = prefixes.effectiveCommandIndex(words);
        if (index == -1) {
            return false;
        }
        Optional<Interpreter> resolved = Interpreter.resolve(text.stripPath(words.get(index)));
        if (resolved.isEmpty()) {
            return false;
        }
        Interpreter spec = resolved.orElseThrow();
        List<String> flags = spec.programBearingWords();
        boolean caseInsensitive = spec.isCaseInsensitive();
        boolean sawStdinFlag = false;
        for (int j = index + 1; j < words.size(); j++) {
            String word = words.get(j);
            if (startsWithAny(word, flags, caseInsensitive)) {
                return false;
            }
            if ("-s".equals(word)) {
                sawStdinFlag = true;
                continue;
            }
            if ("--".equals(word)) {
                boolean hasNext = j + 1 < words.size();
                return sawStdinFlag || !hasNext || STDIN_PATHS.contains(words.get(j + 1));
            }
            if (STDIN_PATHS.contains(word)) {
                return true;
            }
            if (word.isEmpty() || !isFlagPrefix(word.charAt(0), caseInsensitive)) {
                return false;
            }
        }
        return true;
    }

    private Optional<ProgramRef> nextWordAsProgram(List<String> words, int flagIndex, String flag) {
        int next = flagIndex + 1;
        return next < words.size() ? Optional.of(new ProgramRef(words.get(next), flag, next)) : Optional.empty();
    }

    private record AttachedMatch(String flag, String rest) {
    }

    private boolean startsWithAny(String word, List<String> flags, boolean caseInsensitive) {
        return firstSameFlag(word, flags, caseInsensitive) != null
            || firstAttachedFlag(word, flags, caseInsensitive) != null;
    }

    private String firstSameFlag(String word, List<String> flags, boolean caseInsensitive) {
        if (caseInsensitive) {
            String canonical = canonicalPowerShellFlag(word);
            if (canonical != null) {
                return canonical;
            }
        }
        for (String flag : flags) {
            if (sameFlag(word, flag, caseInsensitive)) {
                return flag;
            }
        }
        return null;
    }

    private AttachedMatch firstAttachedFlag(String word, List<String> flags, boolean caseInsensitive) {
        if (caseInsensitive) {
            return attachedPowerShellFlag(word);
        }
        for (String flag : flags) {
            if (word.startsWith(flag) && word.length() > flag.length()) {
                return new AttachedMatch(flag, word.substring(flag.length()));
            }
        }
        return null;
    }

    private static boolean isFlagPrefix(char ch, boolean caseInsensitive) {
        return ch == '-' || (caseInsensitive && (ch == '/' || ch == 0x2013 || ch == 0x2014 || ch == 0x2015));
    }

    private static boolean isPowerShellFileFlag(String lowerName) {
        return !lowerName.isEmpty() && "file".startsWith(lowerName);
    }

    private static String extractPowerShellFileArg(List<String> words, int flagIndex, int split) {
        if (split > 0) {
            String rest = words.get(flagIndex).substring(split);
            if (rest.startsWith(":") || rest.startsWith("=")) {
                rest = rest.substring(1);
            }
            return rest.isEmpty() ? null : rest;
        }
        return flagIndex + 1 < words.size() ? words.get(flagIndex + 1) : null;
    }

    private static boolean isPowerShellValueFlag(String lowerName) {
        if (POWERSHELL_VALUE_FLAG_ALIASES.contains(lowerName)) {
            return true;
        }
        if (lowerName.length() < 2) {
            return false;
        }
        if ("encodedcommand".startsWith(lowerName) || "commandwithargs".startsWith(lowerName)) {
            return false;
        }
        for (String canonical : POWERSHELL_VALUE_FLAG_CANONICALS) {
            if (canonical.startsWith(lowerName)) {
                return true;
            }
        }
        return false;
    }

    private static String canonicalPowerShellFlag(String word) {
        if (word.length() < 2 || !isFlagPrefix(word.charAt(0), true)) {
            return null;
        }
        String lower = "-" + word.substring(1).toLowerCase(Locale.ROOT);
        if ("-ec".equals(lower) || "-encodedcommand".startsWith(lower)) {
            return "-EncodedCommand";
        }
        if ("-cwa".equals(lower) || "-commandwithargs".startsWith(lower)) {
            return "-Command";
        }
        return null;
    }

    private static AttachedMatch attachedRawQuotedPowerShellFlag(String rawWord, String unquotedWord) {
        if (rawWord.length() < 3 || !isFlagPrefix(rawWord.charAt(0), true)) {
            return null;
        }
        int split = findAttachedSplitIndex(rawWord);
        if (split < 2) {
            return null;
        }
        char delim = rawWord.charAt(split);
        if (delim != '"' && delim != '\'') {
            return null;
        }
        String canonical = canonicalPowerShellFlag(rawWord.substring(0, split));
        if (canonical == null) {
            return null;
        }
        String unquotedValue = unquotedWord.length() > split ? unquotedWord.substring(split) : "";
        return new AttachedMatch(canonical, ":" + unquotedValue);
    }

    private static AttachedMatch attachedPowerShellFlag(String word) {
        if (word.length() < 3 || !isFlagPrefix(word.charAt(0), true)) {
            return null;
        }
        int split = findAttachedSplitIndex(word);
        if (split >= 2) {
            String canonical = canonicalPowerShellFlag(word.substring(0, split));
            if (canonical != null) {
                return new AttachedMatch(canonical, word.substring(split));
            }
        }
        return null;
    }

    private static int findAttachedSplitIndex(String word) {
        for (int i = 1; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c == '=' || c == ':' || c == '"' || c == '\'' || Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                return i;
            }
        }
        return -1;
    }

    private boolean hasAttachedValueDelimiter(String rest, boolean caseInsensitive) {
        if (text.containsSpace(rest) || rest.startsWith("=")) {
            return true;
        }
        return caseInsensitive && (rest.startsWith(":") || rest.startsWith("\"") || rest.startsWith("'"));
    }

    /** The short flag (two characters) that a bundle such as {@code -xc} contains, scanning its letters in order, or null (CL-I04 item 3). */
    private String clusterCarriesFlag(String word, List<String> flags, boolean caseInsensitive) {
        String normalized = (caseInsensitive && word.length() > 1 && isFlagPrefix(word.charAt(0), true)) ? "-" + word.substring(1) : word;
        if (!FLAG_CLUSTER.matcher(normalized).matches()) {
            return null;
        }
        String body = caseInsensitive ? normalized.substring(1).toLowerCase(Locale.ROOT) : normalized.substring(1);
        for (int n = 0; n < body.length(); n++) {
            char letter = body.charAt(n);
            for (String flag : flags) {
                if (flag.length() != 2) {
                    continue;
                }
                char flagLetter = caseInsensitive ? Character.toLowerCase(flag.charAt(1)) : flag.charAt(1);
                if (flagLetter == letter) {
                    return flag;
                }
            }
        }
        return null;
    }

    private boolean sameFlag(String word, String flag, boolean caseInsensitive) {
        if (!caseInsensitive) {
            return word.equals(flag);
        }
        String canonicalWord = canonicalPowerShellFlag(word);
        String canonicalFlag = canonicalPowerShellFlag(flag);
        if (canonicalWord != null && canonicalFlag != null) {
            return canonicalWord.equals(canonicalFlag);
        }
        String normalizedWord = (!word.isEmpty() && isFlagPrefix(word.charAt(0), true)) ? "-" + word.substring(1) : word;
        return normalizedWord.toLowerCase(Locale.ROOT).equals(flag.toLowerCase(Locale.ROOT));
    }

    private boolean skippableBetweenFlags(String word, boolean caseInsensitive) {
        return word.isEmpty() || isFlagPrefix(word.charAt(0), caseInsensitive);
    }
}
