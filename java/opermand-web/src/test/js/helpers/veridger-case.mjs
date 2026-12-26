// Declares the Veridger TEST_CASE_KIND code for a JS test file (no-op at runtime).
export function veridgerKind(_kind) {}

// Marks a node:test callback with one or more Veridger test case numbers (pass-through at runtime).
export function veridgerCase(_caseIds, fn) {
    return fn;
}
