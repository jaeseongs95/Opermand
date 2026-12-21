package io.github.jaeseongs95.opermand.archchecks;

/**
 * Shared typed rule identifiers referenced across bytecode rules, source scanning, architecture tests, and rule fixtures.
 */
enum RuleIds {

    OUT("A-OUT"),
    STACK("A-STACK"),
    VALUE("A-VALUE"),
    ENV("A-ENV"),
    JSON("A-JSON"),
    TIME("A-TIME"),
    OS("A-OS"),
    THREAD("A-THREAD"),
    PROCESS("A-PROCESS"),
    NATIVE("A-NATIVE"),
    MINA("A-MINA"),
    RFB_ISOLATION("A-RFB-ISOLATION"),
    STARTUP_SEQUENCE("A-STARTUP-SEQUENCE"),
    NO_LOCAL_PROCESS("A-NO-LOCAL-PROCESS"),
    NO_RETRY_EXEC("A-NO-RETRY-EXEC"),
    SSH_NO_PLATFORM_BRANCH("A-SSH-NO-PLATFORM-BRANCH"),
    REMOTE_RESULT("A-REMOTE-RESULT"),
    AUDIT_BOUNDARY("A-AUDIT-BOUNDARY"),
    DIR("A-DIR"),
    DOMAIN("A-DOMAIN"),
    CYCLE("A-CYCLE"),
    STRING("A-STRING"),
    JDBC("A-JDBC"),
    WEB("A-WEB"),
    UTIL("A-UTIL"),
    DIP("A-DIP"),
    ENCAP("A-ENCAP"),
    LSP("A-LSP"),
    LOMBOK("A-LOMBOK"),
    REFLECT("A-REFLECT"),
    OPTIONAL_SLOT("A-OPTIONAL-SLOT"),
    OPTIONAL_GET("A-OPTIONAL-GET"),
    CHARSET("A-CHARSET"),
    SLEEP("A-SLEEP"),
    TX_BOUNDARY("A-TX-BOUNDARY"),
    TX_NO_FILE_IO("A-TX-NO-FILE-IO"),
    SWALLOWED_CATCH("A-SWALLOWED-CATCH"),
    MCP_TOOL("A-MCP-TOOL"),
    OAUTH_APP_ISOLATION("A-OAUTH-APP-ISOLATION"),
    WEB_PORT_ISOLATION("A-WEB-PORT-ISOLATION"),
    EXPLICIT_WIRING("A-EXPLICIT-WIRING"),
    WEB_NO_STORE("A-WEB-NO-STORE");

    private final String id;

    RuleIds(String id) {
        this.id = id;
    }

    String id() {
        return id;
    }

    @Override
    public String toString() {
        return id;
    }
}
