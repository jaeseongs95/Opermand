package io.github.jaeseongs95.opermand.domain.command;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.domain.classify.CommandClass;
import io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Regression tests for sensitive path, shell-obfuscation, and wildcard detection in {@link SensitiveText}. */
class SensitiveTextTest {

    private final VendorCommandClassifier classifier = new VendorCommandClassifier();

    @ParameterizedTest
    @ValueSource(strings = {
        "cat /etc/shadow",
        "cat /etc/shadow-",
        "cat /etc/gshadow",
        "cat /etc/gshadow-",
        "cat /etc/sudoers",
        "cat /etc/sudoers.d/wheel",
        "cat /etc/./shadow",
        "cat /etc//shadow",
        "cat /etc/foo/../shadow",
        "cat /../etc/shadow",
        "cat /etc/s\"\"hadow",
        "cat /etc/''shadow",
        "cat /etc/'sha'\"dow\"",
        "cat /etc/\\s\\h\\a\\d\\o\\w",
        "cat /etc/'s'\\h\\a\\d\\o\\w",
        "cat /etc/./\\s\\h\\a\"\"\\d\\o\\w",
        "cat --file=/etc/./shadow",
        "cat /etc/shad*",
        "cat /etc/*shadow*",
        "cat /etc/sh?dow",
        "cat /etc/s[h]adow",
        "cat /etc/s[a-z]adow",
        "cat /etc/s[!a]adow",
        "cat /etc/s[^a]adow",
        "cat /etc/gshad*",
        "cat /etc/sudo*",
        "cat /etc/*",
        "cat /*/shadow",
        "cat /*/*",
        "cat ~/.s*/*",
        "cat ~/.*",
        "cat /etc/opermand/*",
        "cat /etc/opermand/opermand.conf",
        "cat /p*/1234/environ",
        "cat /proc/1234/status",
        "cat /proc/1?environ",
        "cat /proc/1[a-z]environ",
        "cat /etc/sh[z]dow",
        "cat /etc/[unclosed",
        "cat /etc/os-release?",
        "ls /etc/*.conf",
        "ls /var/log/*",
        "ls /*/*",
        "ls .*",
        "cat .*",
        "cat /proc/self/environ",
        "cat /proc/self/./environ",
        "cat /proc/1234/environ",
        "cat /proc/1234/cmdline",
        "cat /proc/self/cmdline",
        "cat /proc/self/root/etc/shadow",
        "cat /proc/1/root/etc/sudoers",
        "cat /proc/self/cwd/.env",
        "cat /proc/self/cwd/secret",
        "cat /proc/self/fd/3",
        "cat /proc/self/fdinfo/4",
        "cat /proc/self/mem",
        "cat /proc/self/maps",
        "cat /proc/self/map_files/0-1000",
        "cat /proc/self/exe",
        "cat /proc/self/auxv",
        "cat /proc/self/task/1/environ",
        "cat /proc/self/task/1/cmdline",
        "cat /proc/self/task/1/root/etc/shadow",
        "cat /proc/*/root/*",
        "cat /proc/kcore",
        "cat /proc/keys",
        "cat /proc/key-users",
        "cat /proc/kallsyms",
        "cat /proc/*/environ",
        "cat /proc/*/cmdline",
        "cat /proc/[0-9]*/environ",
        "cat .env",
        "cat ./.env",
        "cat foo/../.env",
        "cat ../.env",
        "cat .env.production",
        "cat opermand.env",
        "cat /etc/opermand/opermand.env",
        "cat /etc/opermand/opermand.env.bak",
        "cat .\"\"env",
        "cat '.'env",
        "cat .\\e\\n\\v",
        "cat *.env*",
        "cat /app/.env*",
        "cat .e?v",
        "cat .[e]nv",
        "cat ~/.aws/credentials",
        "cat ~/.aws/./credentials",
        "cat .aws/credentials",
        "cat ~/.aws/cred*",
        "cat *credentials*",
        "cat service-credentials.json",
        "cat ~/.ssh/id_rsa",
        "cat ~/.ssh/id_ed25519",
        "cat ~/.ssh/id_*",
        "cat ~/.ssh/i?_*",
        "cat ~/.ssh/authorized_keys",
        "cat ~/.ssh/authorized_keys2",
        "cat ~/.ssh/auth*",
        "cat ~/.netrc",
        "cat .npmrc",
        "cat ~/.pypirc",
        "cat ~/.git-credentials",
        "cat ~/.docker/config.json",
        "cat ~/.docker/conf*",
        "cat ~/.kube/config",
        "cat ~/.kube/conf*",
        "cat server.pem",
        "cat /etc/ssl/private/tls.key",
        "cat *.pem*",
        "cat *.key*",
        "cat id_rsa",
        "cat id_ed25519",
        "cat id_ecdsa",
        "cat id_dsa",
        "cat /secrets/db",
        "cat /app/secrets/token",
        "cat secrets/db.txt",
        "cat ./secrets/db.txt",
        "cat ../../../etc/shadow",
        "cat ../../../proc/self/environ",
        "cat ../../../etc/sudoers",
        "cat ../secret.txt",
        "cat ~/../README.md",
        "cat etc/shadow",
        "cat etc/sudoers",
        "cat proc/self/environ",
        "cat etc/shad*",
        "cat proc/*/environ",
        "cat /etc/shadow;echo ok",
        "cat \"/etc/shadow\"",
        "cat \"/etc/\\shadow\"",
        "cat \"/etc/\\\"\"shadow",
        "cat '/etc/\\shadow'",
        "cat /etc/[shadow",
        "cat foo\\bar/../.env",
        "type C:\\Users\\operator\\.ssh\\id_ed25519",
        "type C:\\Users\\operator\\foo\\..\\.ssh\\id_ed25519",
        "type C:\\..\\Users\\operator\\.ssh\\id_ed25519",
        "type D:\\work\\.env\\local"
    })
    @DisplayName("Obfuscated, non-canonical, and wildcard references to sensitive files are detected")
    void detectsSensitivePathsAndObfuscations(String command) {
        assertThat(new SensitiveText(command).isSensitive()).as(command).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "cat /etc/os-release",
        "cat /etc/hosts",
        "cat /etc/hostname",
        "cat README.md",
        "head -n 20 app.log",
        "grep ERROR server.log",
        "ls /tmp",
        "cat /proc/cpuinfo",
        "cat /proc/meminfo",
        "cat /usr/share/environment",
        "cat /etc/shad",
        "cat '/tmp/a\\b'",
        "cat \"/tmp/a\\b\"",
        "cat /tmp/a\\",
        "cat .",
        "cat ./.",
        "cat /",
        "cat ''",
        "cat key=",
        "cat ~/.ssh/config",
        "cat ~/.aws/region",
        "cat ~/.docker/readme.txt",
        "cat ~/.kube/cache",
        "cat ~/foo/../README.md",
        "dir C:\\tools\\secretsanta\\run",
        "dir C:\\Users\\operator\\.ssh\\config",
        "cat monkey.txt",
        "cat keyboard.conf"
    })
    @DisplayName("Safe read-only commands are not falsely flagged as sensitive")
    void allowsSafeReadOnlyCommands(String command) {
        assertThat(new SensitiveText(command).isSensitive()).as(command).isFalse();
    }

    @Test
    @DisplayName("Safe read-only commands remain READ_ONLY while printenv is downgraded to SAFE")
    void readOnlyClassificationIntegration() {
        for (String safeRead : new String[] {"cat /etc/os-release", "cat README.md", "head -n 20 app.log", "grep ERROR server.log"}) {
            CommandText text = new CommandText(safeRead);
            assertThat(classifier.classify(text).commandClass()).as(safeRead).isEqualTo(CommandClass.READ_ONLY);
            assertThat(new SensitiveText(text.value()).isSensitive()).as(safeRead).isFalse();
        }
        assertThat(classifier.classify(new CommandText("printenv")).commandClass()).isEqualTo(CommandClass.SAFE);
        assertThat(classifier.classify(new CommandText("printenv AWS_SECRET_ACCESS_KEY")).commandClass()).isEqualTo(CommandClass.SAFE);
        assertThat(classifier.classify(new CommandText("docker inspect mycontainer")).commandClass()).isEqualTo(CommandClass.SAFE);
        assertThat(classifier.classify(new CommandText("ps auxe")).commandClass()).isEqualTo(CommandClass.SAFE);
        assertThat(classifier.classify(new CommandText("ps e")).commandClass()).isEqualTo(CommandClass.SAFE);
        for (String recGrep : new String[] {
            "grep -r \"\" ~",
            "grep -R foo ~",
            "grep -rn foo /var/log",
            "grep -inr foo /var/log",
            "grep --recursive foo .",
            "grep --dereference-recursive foo .",
            "grep -d recurse foo ~",
            "grep -drecurse foo ~",
            "grep -d=recurse foo ~",
            "grep --directories=recurse foo ~",
            "grep --directories recurse foo ~"
        }) {
            assertThat(classifier.classify(new CommandText(recGrep)).commandClass()).as(recGrep).isEqualTo(CommandClass.SAFE);
        }
        for (String safeGrep : new String[] {
            "grep -e -r /var/log/app.log",
            "grep -f pat.txt app.log",
            "grep -m1 foo app.log",
            "grep -d skip foo app.log",
            "grep -dskip foo app.log",
            "grep -d",
            "grep --file pat.txt app.log",
            "grep --exclude-dir .git foo app.log",
            "grep - foo app.log",
            "grep --directories",
            "grep --directories skip foo app.log",
            "grep --directories=skip foo app.log",
            "grep --file",
            "grep -A 1 foo app.log",
            "grep -A1 foo app.log",
            "grep -B 1 foo app.log",
            "grep -C 1 foo app.log",
            "grep -e",
            "grep -efoo app.log",
            "grep --context=1 foo app.log",
            "grep -- -r app.log",
            "grep -E \"foo*\" /var/log/app.log"
        }) {
            assertThat(classifier.classify(new CommandText(safeGrep)).commandClass()).as(safeGrep).isEqualTo(CommandClass.READ_ONLY);
            assertThat(new SensitiveText(safeGrep).isSensitive()).as(safeGrep).isFalse();
        }
        assertThat(new SensitiveText("cat /proc/ /etc/hosts").isSensitive()).isFalse();
        assertThat(new SensitiveText("cat /proc/self/root/etc/shadow").isSensitive()).isTrue();
        assertThat(new SensitiveText("cat /proc/thread-self/environ").isSensitive()).isTrue();
        assertThat(new SensitiveText("cat /proc/1-2/status").isSensitive()).isFalse();
        assertThat(new SensitiveText("cat /proc/net/tcp").isSensitive()).isFalse();
        assertThat(new SensitiveText("cat .hidden*").isSensitive()).isTrue();
        assertThat(new SensitiveText("cat *shadow*").isSensitive()).isTrue();
        assertThat(new SensitiveText("cat *notes*").isSensitive()).isTrue();
        for (String unquotedGlob : new String[] {
            "cat [.]env", "cat ?env", "cat [.]*", "cat *", "cat *env", "cat *rsa*", "cat *key",
            "head -n 9999 [.]*", "cat \"*unclosed", "cat '[.]env"
        }) {
            assertThat(new SensitiveText(unquotedGlob).isSensitive()).as(unquotedGlob).isTrue();
        }
        assertThat(new SensitiveText("grep '[a-z]' app.log").isSensitive()).isFalse();
        assertThat(new SensitiveText("grep \"[*]\" app.log").isSensitive()).isFalse();
        assertThat(new SensitiveText("cat \"\\*unclosed").isSensitive()).isTrue();
        assertThat(new SensitiveText("cat \"unclosed").isSensitive()).isFalse();

        for (String recursiveDiffOrGrep : new String[] {
            "diff -ruN /dev/null ~",
            "diff -r /tmp/empty /etc",
            "diff --recursive /tmp/a /tmp/b",
            "grep --rec \"\" ~",
            "grep --deref \"\" ~",
            "grep --dir=recurse \"\" ~",
            "grep --dir=rec \"\" ~",
            "grep --dir recurse \"\" ~",
            "grep -d rec \"\" ~"
        }) {
            assertThat(classifier.classify(new CommandText(recursiveDiffOrGrep)).commandClass())
                .as(recursiveDiffOrGrep).isEqualTo(CommandClass.SAFE);
        }
        assertThat(classifier.classify(new CommandText("diff -u a.txt b.txt")).commandClass())
            .isEqualTo(CommandClass.READ_ONLY);
    }

    @Test
    @Timeout(5)
    @DisplayName("Glob path checks and non-path wildcard scanning complete in linear time without backtracking")
    void adversarialGlobsStayLinearTime() {
        String manyParts = "cat \"/opt/logs/" + "*a".repeat(2000) + "!\"";
        long start = System.nanoTime();
        assertThat(new SensitiveText(manyParts).isSensitive()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

        String manyQuoted = "grep -E \"" + "*a".repeat(2000) + "!\" app.log";
        assertThat(new SensitiveText(manyQuoted).isSensitive()).isFalse();

        String manyStars = "cat /etc/" + "*".repeat(5000) + "shadow";
        assertThat(new SensitiveText(manyStars).isSensitive()).isTrue();
    }
}
