package io.github.jaeseongs95.opermand.domain.command;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The rule judgment at intake, decided from values only. The order of a command line is the lead's decision Q2: deny list, read-only, allow
 * list, anything else is the owner's.
 */
@VeridgerKind("SEC")
class RuleApprovalPolicyTest {

    private final RuleApprovalPolicy policy = new RuleApprovalPolicy();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0232")
    @Test
    @DisplayName("a command whose names are all on the allow list is executed by rule; one unlisted name, or an unsure line, is the owner's")
    void allowListRunsTheCommand() {
        TargetRule rule = RuleFixture.rule().commands("ls").build();
        assertThat(command(rule, "ls /tmp", complete("ls"), false)).isEqualTo(DecisionReason.COMMAND_SET);
        assertThat(command(rule, "ls | rm x", complete("ls", "rm"), false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(command(rule, "ls $(cat x)", new CommandLineAnalysis(List.of("ls"), Completeness.INCOMPLETE, SudoUse.NO_SUDO), false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0233")
    @Test
    @DisplayName("a denied name is refused, also inside sudo /bin/rm; the deny list wins over the allow list")
    void deniedIsRefused() {
        TargetRule rule = RuleFixture.rule().commands("sudo", "rm").denied("rm").sudo().build();
        assertThat(command(rule, "sudo /bin/rm /tmp/x", sudoNames("sudo", "rm"), false)).isEqualTo(DecisionReason.POLICY_DENIED);
        assertThat(DecisionReason.POLICY_DENIED.kind()).isEqualTo(DecisionKind.DENY);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0234")
    @Test
    @DisplayName("a command no rule covers, and a target without a rule, is the owner's: nothing is pre-approved and nothing is refused")
    void noRuleIsReview() {
        assertThat(command(RuleFixture.rule().commands("ls").build(), "uname -a", complete("uname"), false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(decide(new RuleLookup.NoRule(), shell("uname -a", complete("uname")), false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(DecisionReason.NO_MATCHING_RULE.kind()).isEqualTo(DecisionKind.REVIEW);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0235")
    @Test
    @DisplayName("sudo is the owner's unless the automaticSudo switch is on and the other names are listed")
    void sudoNeedsItsSwitch() {
        CommandLineAnalysis analysis = sudoNames("sudo", "systemctl");
        assertThat(command(RuleFixture.rule().commands("systemctl").build(), "sudo systemctl status x", analysis, false)).isEqualTo(DecisionReason.SUDO_NOT_ENABLED);
        assertThat(command(RuleFixture.rule().commands("systemctl").sudo().build(), "sudo systemctl status x", analysis, false)).isEqualTo(DecisionReason.COMMAND_SET);
        assertThat(command(RuleFixture.rule().commands("ls").sudo().build(), "sudo systemctl status x", analysis, false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0236")
    @Test
    @DisplayName("the order is deny list, read-only, allow list, the owner's: a read-only command runs without a rule, the deny list also stops a read-only command")
    void readOnlyComesAfterTheDenyList() {
        assertThat(decide(new RuleLookup.NoRule(), shell("cat /etc/os-release", complete("cat")), true)).isEqualTo(DecisionReason.READ_ONLY);
        assertThat(command(RuleFixture.rule().denied("cat").build(), "cat /etc/os-release", complete("cat"), true)).isEqualTo(DecisionReason.POLICY_DENIED);
        assertThat(command(RuleFixture.rule().commands("cat").build(), "cat /etc/os-release", complete("cat"), true)).as("read-only is asked before the allow list").isEqualTo(DecisionReason.READ_ONLY);
        assertThat(command(RuleFixture.rule().build(), "touch x", complete("touch"), false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(DecisionReason.READ_ONLY.isAutomatic()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0237")
    @Test
    @DisplayName("the test server switch lifts the deny list and the sudo screening, for commands and for files")
    void testServerBypass() {
        TargetRule rule = RuleFixture.rule().denied("rm").testServer().build();
        assertThat(command(rule, "rm -rf /tmp/x", complete("rm"), false)).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);
        assertThat(command(rule, "sudo id", sudoNames("sudo", "id"), false)).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);
        assertThat(policy.decideUpload(new RuleLookup.Rule(rule), true, true, false)).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);
        assertThat(policy.decideDownload(new RuleLookup.Rule(rule), true, false)).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);
        assertThat(command(RuleFixture.rule().denied("rm").build(), "rm x", complete("rm"), false)).isEqualTo(DecisionReason.POLICY_DENIED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0238")
    @Test
    @DisplayName("submitted source never runs by rule alone: the owner's with a reason for each unmet condition, refused for a denied word, run on the test server")
    void submittedSource() {
        ApprovalSubject source = new ApprovalSubject.SubmittedSource(new CommandText("python3 -I -"), complete("python3"), "python3 -I -\nprint(1)\n[]",
            ApprovalSubject.EvidenceSize.WITHIN_LIMIT);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().pythonSource().sudo().build()), source, false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().build()), source, false)).isEqualTo(DecisionReason.SOURCE_EXECUTION_NOT_ENABLED);
        assertThat(decide(new RuleLookup.NoRule(), source, false)).isEqualTo(DecisionReason.SOURCE_EXECUTION_NOT_ENABLED);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().pythonSource().build()), source, false)).isEqualTo(DecisionReason.SOURCE_PRIVILEGE_POLICY_REVIEW);
        ApprovalSubject withDenied = new ApprovalSubject.SubmittedSource(new CommandText("python3 -I -"), complete("python3"), "python3 -I -\nos.system(\"rm x\")\n[]",
            ApprovalSubject.EvidenceSize.WITHIN_LIMIT);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().pythonSource().sudo().denied("rm").build()), withDenied, false)).isEqualTo(DecisionReason.POLICY_DENIED);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().pythonSource().sudo().denied("rm").build()), source, false)).isEqualTo(DecisionReason.SOURCE_COMMAND_POLICY_REVIEW);
        assertThat(decide(new RuleLookup.Rule(RuleFixture.rule().testServer().build()), source, false)).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0239")
    @Test
    @DisplayName("an upload runs by rule only under its switch with a confined root, without overwriting or elevation; it is never refused")
    void uploads() {
        RuleLookup on = new RuleLookup.Rule(RuleFixture.rule().uploads().build());
        assertThat(policy.decideUpload(on, false, false, true)).isEqualTo(DecisionReason.AUTOMATIC_UPLOAD);
        assertThat(policy.decideUpload(on, false, false, false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideUpload(on, false, true, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideUpload(on, true, false, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideUpload(new RuleLookup.Rule(RuleFixture.rule().build()), false, false, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideUpload(new RuleLookup.NoRule(), false, false, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(DecisionReason.AUTOMATIC_UPLOAD.kind()).isEqualTo(DecisionKind.EXECUTE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0240")
    @Test
    @DisplayName("a download runs by rule under its switch with a confined root; elevation also needs the sudo switch")
    void downloads() {
        RuleLookup on = new RuleLookup.Rule(RuleFixture.rule().downloads().build());
        assertThat(policy.decideDownload(on, false, true)).isEqualTo(DecisionReason.AUTOMATIC_DOWNLOAD);
        assertThat(policy.decideDownload(on, false, false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideDownload(on, true, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideDownload(new RuleLookup.Rule(RuleFixture.rule().downloads().sudo().build()), true, true)).isEqualTo(DecisionReason.AUTOMATIC_DOWNLOAD);
        assertThat(policy.decideDownload(new RuleLookup.Rule(RuleFixture.rule().downloads().sudo().build()), true, false)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideDownload(new RuleLookup.Rule(RuleFixture.rule().build()), false, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
        assertThat(policy.decideDownload(new RuleLookup.NoRule(), false, true)).isEqualTo(DecisionReason.NO_MATCHING_RULE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0241")
    @Test
    @DisplayName("Windows deny rules reject obfuscated cmdlets, module-qualified cmdlets, and absolute paths in both shell commands and submitted source")
    void windowsDenyRulesBlockObfuscatedQualifiedAndAbsoluteNames() {
        TargetRule windowsRule = RuleFixture.rule()
            .windows()
            .pythonSource()
            .sudo()
            .denied(
                "C:\\Windows\\System32\\cmd.exe",
                "powershell.exe",
                "C:\\Program Files\\My App\\bad tool.exe",
                "Microsoft.PowerShell.Utility\\Invoke-Expression",
                "Microsoft.PowerShell.Management\\Remove-Item",
                "C:\\scripts\\evil.ps1",
                "danger.bat"
            )
            .build();
        RuleLookup lookup = new RuleLookup.Rule(windowsRule);
        CommandLineAnalysis incomplete = new CommandLineAnalysis(List.of(), Completeness.INCOMPLETE, SudoUse.NO_SUDO);

        for (String deniedShell : List.of(
            "powershell.exe -Command \"C:\\Windows\\System32\\cmd.exe /c whoami\"",
            "C:/Windows/System32/cm^d.exe /c whoami",
            "cmd /c echo ok",
            "C:\\Windows\\System32\\cmd /c echo ok",
            "C:cmd /c whoami",
            "powershell -c whoami",
            "C:\\scripts\\evil arg",
            "danger arg",
            "& ('cm'+'d.exe') /c echo ok",
            "& ('cm' + 'd') /c echo ok",
            "& (('Rem') + ('ove-Item')) C:\\temp\\x",
            "& ('Rem'+'ove-Item') C:\\temp\\x",
            "& \"C:\\Program Files\\My App\\bad tool.exe\" arg",
            "& \"C:/Program Files/My App/bad tool\" arg",
            "& ('C:\\Program ' + 'Files\\My App\\bad tool.exe') arg",
            "remove-item C:\\temp\\x",
            "REMOVE-ITEM C:\\temp\\x",
            "Re`move-I`tem C:\\temp\\x",
            "remove" + Character.toString(0x2019) + "-item C:\\temp\\x",
            "in'voke-ex\"pression 'whoami'",
            "Microsoft.PowerShell.Utility\\Invoke-Expression 'whoami'"
        )) {
            assertThat(command(windowsRule, deniedShell, incomplete, false))
                .as(deniedShell)
                .isEqualTo(DecisionReason.POLICY_DENIED);
        }

        CommandLineAnalysis pythonLauncher = complete("c:\\python312\\python.exe");
        for (String deniedSourcePayload : List.of(
            "C:\\Python312\\python.exe -I - [\"C:\\Windows\\System32\\cmd.exe\", \"/c\", \"whoami\"]",
            "C:\\Python312\\python.exe -I - [\"C:/Windows/System32/cm^d.exe\"]",
            "C:\\Python312\\python.exe -I - [\"cmd\", \"/c\", \"whoami\"]",
            "C:\\Python312\\python.exe -I - [\"C:\\\\Program Files\\\\My App\\\\bad tool.exe\"]",
            "C:\\Python312\\python.exe -I - [\"& ('cm'+'d.exe') /c whoami\"]",
            "C:\\Python312\\python.exe -I - [\"Microsoft.PowerShell.Utility\\Invoke-Expression\"]",
            "C:\\Python312\\python.exe -I - [\"Re`move-I`tem\"]",
            "C:\\Python312\\python.exe -I - [\"remove" + Character.toString(0x2019) + "-item\"]"
        )) {
            ApprovalSubject source = new ApprovalSubject.SubmittedSource(
                new CommandText("C:\\Python312\\python.exe -I -"),
                pythonLauncher,
                deniedSourcePayload,
                ApprovalSubject.EvidenceSize.WITHIN_LIMIT
            );
            assertThat(source.deniedBy(windowsRule)).as(deniedSourcePayload).isTrue();
            assertThat(decide(lookup, source, false)).as(deniedSourcePayload).isEqualTo(DecisionReason.POLICY_DENIED);
        }

        assertThat(windowsRule.denies(complete("microsoft.powershell.utility\\get-date"), new CommandText("Microsoft.PowerShell.Utility\\Get-Date")))
            .isFalse();
        assertThat(windowsRule.denies(incomplete, new CommandText("mycmd /c echo ok"))).isFalse();
        assertThat(windowsRule.denies(incomplete, new CommandText("\"C:\\Program Files\\My App\\bad tooling.exe\" arg"))).isFalse();
        assertThat(windowsRule.denies(incomplete, new CommandText("C:\\Program Files\\My App\\mybad tool.exe arg"))).isFalse();
        assertThat(SourceContract.NONE.wire()).isEqualTo("none");
        assertThat(SourceContract.PYTHON_SOURCE_V1.wire()).isEqualTo("python-source-v1");
        assertThat(SourceContract.fromWire("none")).contains(SourceContract.NONE);
        assertThat(SourceContract.fromWire("python-source-v1")).contains(SourceContract.PYTHON_SOURCE_V1);
        assertThat(SourceContract.fromWire(null)).isEmpty();
        assertThat(SourceContract.fromWire("")).isEmpty();
        assertThat(SourceContract.fromWire(" none ")).isEmpty();
        assertThat(SourceContract.fromWire("NONE")).isEmpty();
        assertThat(SourceContract.fromWire("PYTHON_SOURCE_V1")).isEmpty();
        assertThat(SourceContract.fromWire("unknown")).isEmpty();
        TargetRule linuxDenied = RuleFixture.rule().denied("rm").build();
        CommandLineAnalysis incompleteAnalysis = new CommandLineAnalysis(List.of(), Completeness.INCOMPLETE, SudoUse.NO_SUDO);
        for (String deniedPosix : List.of(
            "$'\\x72\\x6d' -f /tmp/x",
            "$'\\162\\155' -f /tmp/x",
            "$'\\u0072m' -f /tmp/x",
            "# '\n$'\\x72\\x6d' /tmp/x",
            "# \"\n$'\\x72\\x6d' /tmp/x",
            "echo ok # '\n$'\\x72\\x6d' /tmp/x",
            "r\\\nm /tmp/x",
            "r\\\r\nm /tmp/x",
            "{r,x}m /tmp/x",
            "r{m,x} /tmp/x",
            "r{l..n} /tmp/x",
            "{ r{m,x} /tmp/x; }",
            "{ {r,x}m /tmp/x; }",
            "{ r{l..n} /tmp/x; }",
            "echo {; r{m,x} /tmp/x",
            "'r'{m,x} /tmp/x",
            "\"r\"{m,x} /tmp/x",
            "r''{m,x} /tmp/x",
            "{r,x}''m /tmp/x",
            "/bin/{r,x}{m,x}{,a}{,b}{,c}{,d} /tmp/x",
            "$(r{m,x}{,1}{,2}{,3}{,4}{,5})",
            "echo $'\\' #' ; $'\\x72\\x6d' /tmp/x",
            "echo \"\n\" ; $'\\x72\\x6d' /tmp/x",
            "echo '\n' ; $'\\x72\\x6d' /tmp/x"
        )) {
            assertThat(linuxDenied.deniesWords(incompleteAnalysis, deniedPosix)).as(deniedPosix).isTrue();
        }
        assertThat(linuxDenied.deniesWords(incompleteAnalysis, "echo ok")).isFalse();
        assertThat(windowsRule.denies(incomplete, new CommandText("cm^\nd.exe /c whoami"))).isTrue();
        assertThat(windowsRule.denies(incomplete, new CommandText("cm^\r\nd.exe /c whoami"))).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1012")
    @Test
    @DisplayName("WindowsPolicyName rejects non-ASCII trailing whitespace and reserved DOS device segments consistently with WindowsRemotePath")
    void windowsPolicyNameRejectsTrailingUnicodeSpaceAndReservedDevices() {
        for (String rejected : List.of(
            "C:\\a\u00A0\\tool.exe",
            "C:\\CON .exe",
            "C:\\NUL.exe",
            "C:\\COM\u00B9.exe",
            "C:\\PRN\u3000\\tool.exe",
            "CON.exe",
            "NUL.exe",
            "PRN.bat",
            "AUX.cmd",
            "COM1.exe",
            "LPT1.com",
            "CON..exe"
        )) {
            assertThat(WindowsPolicyName.parse(rejected))
                .as(rejected)
                .isInstanceOf(NormalizedName.Rejected.class);
        }
        assertThat(WindowsPolicyName.parse("C:\\tools\\app.exe"))
            .isInstanceOf(NormalizedName.Accepted.class);
    }

    private DecisionReason command(TargetRule rule, String text, CommandLineAnalysis analysis, boolean readOnly) {
        return decide(new RuleLookup.Rule(rule), shell(text, analysis), readOnly);
    }

    /** The judge asks the target platform whether the deny list forbids the line; the tests ask the rule, which is what a Linux target does. */
    private DecisionReason decide(RuleLookup lookup, ApprovalSubject subject, boolean readOnly) {
        boolean denied = lookup instanceof RuleLookup.Rule(TargetRule rule) && subject.deniedBy(rule);
        return policy.decideCommand(lookup, subject, denied, readOnly);
    }

    private static ApprovalSubject shell(String text, CommandLineAnalysis analysis) {
        return new ApprovalSubject.ShellCommand(new CommandText(text), analysis);
    }

    private static CommandLineAnalysis complete(String... names) {
        return new CommandLineAnalysis(List.of(names), Completeness.COMPLETE, SudoUse.NO_SUDO);
    }

    private static CommandLineAnalysis sudoNames(String... names) {
        return new CommandLineAnalysis(List.of(names), Completeness.COMPLETE, SudoUse.USES_SUDO);
    }
}
