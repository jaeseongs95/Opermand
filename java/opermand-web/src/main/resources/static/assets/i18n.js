export const LANG_STORAGE_KEY = 'opermand.lang';

export const STRINGS = {
  en: {
    appTitle: 'Opermand Administration',
    skipToContent: 'Skip to content',
    navLabel: 'Administration navigation',
    navWork: 'Work',
    navHistory: 'History',
    navServers: 'Servers & Policy',
    navDevices: 'Device Tokens',
    navReconciliation: 'Reconciliation',
    navBridge: 'Environment',
    navPreferences: 'Preferences',
    navPendingAria: 'Work ({count} pending)',
    navUnknownAria: 'Reconciliation ({count} unknown)',
    signOut: 'Sign out',
    checkUpdates: 'Check updates',
    releaseNotes: 'Release notes',
    checkingSession: 'Checking session...',
    connectedMode: 'Connected ({mode})',
    authModeToken: 'Token',
    authModeOidc: 'OIDC',
    notSignedIn: 'Not signed in',
    languageLabel: 'Language',
    langAuto: 'Auto ({detected})',
    langEn: 'English',
    langKo: '한국어',
    langNameEn: 'English',
    langNameKo: 'Korean',
    versionAvailable: 'v{current} → v{latest} available',
    versionUnavailableCheck: 'v{current} (check unavailable)',
    versionUpToDate: 'v{current} (up to date)',
    versionUnavailable: 'Version unavailable',
    reconciliationBannerBlocked: 'Blocked: {count}/{budget} unknown operations require reconciliation.',
    reconciliationBannerWarn: 'Warning: {count}/{budget} unknown operations ({percent}% of budget).',
    reconcileNow: 'Reconcile now',
    loadingApp: 'Loading Opermand...',
    loadingData: 'Loading data...',
    sourceCodeLink: 'Source code (AGPL-3.0-or-later)',

    signInTitle: 'Sign in to Opermand',
    tokenModeHint: 'Enter your administrator token to open a browser session.',
    tokenLabel: 'Administrator token',
    showToken: 'Show',
    hideToken: 'Hide',
    toggleTokenVisibility: 'Toggle token visibility',
    signInBtn: 'Sign in',
    oidcModeHint: 'Authenticate with your configured OpenID Connect provider.',
    oidcBtn: 'Sign in with OIDC',
    loginRefused: 'Authentication failed or was refused. Please verify your account and try again.',
    signedOutTitle: 'Signed out',
    signedOutText: 'Your administrator browser session has ended.',
    signInAgain: 'Sign in again',

    workTitle: 'Operations & Approvals',
    workSubtitle: 'Approve or deny pending remote actions requiring owner authorization.',
    allTargets: 'All targets',
    refresh: 'Refresh',
    autoRefreshLabel: 'Auto-refresh (10s)',
    lastUpdated: 'Updated {time}',
    metricPending: 'Pending',
    metricQueued: 'Queued',
    metricRunning: 'Running',
    metricCompleted: 'Completed',
    metricFailed: 'Failed',
    metricDenied: 'Denied',
    metricUnknown: 'Unknown',
    pendingTitle: 'Pending Approvals',
    viewAllInHistory: 'View all in History',
    noPending: 'No pending approvals.',
    noPendingHint: 'New requests requiring owner approval will appear here.',
    approve: 'Approve',
    deny: 'Deny',
    approveSuccess: 'Approved {id}.',
    denySuccess: 'Denied {id}.',
    stepUpRequiredHint: 'Step-up re-authentication is required before approving high-risk operations.',
    stepUpTokenPlaceholder: 'Enter admin token to re-verify',
    stepUpVerifyBtn: 'Verify & Retry',
    stepUpVerified: 'Session re-verified. You can now approve.',
    stepUpOidcHint: 'Re-authenticate with your OIDC identity provider before approving high-risk operations.',
    stepUpOidcAction: 'Re-authenticate with OIDC',
    closePanel: 'Close',
    copyText: 'Copy',
    copiedText: 'Copied!',
    copiedToast: 'Copied to clipboard.',
    copyFailed: 'Copy failed in this browser context.',
    inspectSource: 'Inspect source',
    sourceDetailTitle: 'Source: {id}',
    sourceUnavailable: '(unavailable)',
    readOutput: 'Read output',
    loadMoreOutput: 'Load more ({loaded} / {total})',
    outputFormatLabel: 'Output format',
    outputFormatText: 'Text',
    outputFormatJson: 'JSON',
    outputEmpty: '(empty)',
    downloadLink: 'Get download link',
    downloadCapabilityTitle: 'Download Capability Link',
    createdAtLabel: 'Created: {time}',
    finishedAtLabel: 'Finished: {time}',

    historyTitle: 'Operation History',
    historySubtitle: 'Filter past executions by keyword, server target, status, or local date range.',
    historySearchPlaceholder: 'Search id, target, command...',
    historySearchLabel: 'Search query',
    historyStartDate: 'From date',
    historyEndDate: 'To date',
    invalidDateRange: 'From date must be on or before To date.',
    metricsLoadFailed: 'Unable to load summary metrics right now.',
    clearFilters: 'Reset',
    allStates: 'All states',
    search: 'Search',
    noMatchingHistory: 'No matching history entries.',
    noMatchingHistoryHint: 'Try clearing filters or broadening the date range.',
    colId: 'ID',
    colTarget: 'Target',
    colKind: 'Kind',
    colState: 'State',
    colPreview: 'Command / Path',
    colCreated: 'Created',
    colAction: 'Action',
    inspectDetail: 'Inspect',
    historyDetailTitle: 'Operation Detail: {id}',
    importToPolicy: 'Import to Command Policy',
    prevPage: 'Previous page',
    loadNextPage: 'Load next page',
    pageIndicator: 'Page {page}',

    devicesTitle: 'Device Tokens',
    devicesSubtitle: 'Issue revocable scoped tokens for local CLI or automation clients.',
    devicesGuideTitle: 'What are Device Tokens for?',
    devicesGuidePurpose: 'They let local tools (such as opermand-client or hook watchers) authenticate with Authorization: Bearer pdt1.<id>.<secret> without storing your master BRIDGE_ADMIN_TOKEN.',
    devicesGuideWhen: 'If you only approve commands in this web console, you do not need to issue any device token.',
    devicesGuideAllowed: 'Allowed scope: target discovery, file upload/download, artifact staging, and operation status lookup.',
    devicesGuideBlocked: 'Blocked scope: approving/denying commands, editing command policy/capacity/environment, maintenance APIs, or issuing/revoking tokens.',
    deviceName: 'Device name',
    deviceNamePlaceholder: 'workstation-laptop',
    issueDevice: 'Issue device token',
    copyDeviceTokenOnce: 'Copy this device token now — it will never be shown again:',
    copyToken: 'Copy token',
    issuedDevicesTitle: 'Issued Devices',
    noDevices: 'No device tokens issued.',
    noDevicesHint: 'Issue a device token above when pairing a workstation or CI client.',
    colName: 'Name',
    colStatus: 'Status',
    colActions: 'Actions',
    deviceRevokedStatus: 'Revoked ({time})',
    deviceActiveStatus: 'Active',
    revoke: 'Revoke',
    deviceRevokedSuccess: 'Device token {name} revoked.',

    reconciliationTitle: 'Unknown Operations Reconciliation',
    reconciliationSubtitle: 'Shown only when a mid-execution SSH connection drop or abrupt restart leaves an operation outcome unconfirmed; settles status without re-executing.',
    reconciliationSummary: 'Unknown operations: {count} / {budget}{saturatedSuffix}',
    reconciliationSaturatedSuffix: ' (BLOCKED / SATURATED)',
    noPendingReconciliation: 'No operations awaiting reconciliation.',
    colOperationId: 'Operation ID',
    colFinished: 'Finished',
    reconcileCompleted: 'Confirm completed',
    reconcileFailed: 'Mark failed',
    reconcileNeverRan: 'Mark never ran',
    reconcileConfirmDetail: 'Confirm reconciling operation {id} as "{outcome}"? No remote command will be re-executed.',
    reconcileSuccess: 'Reconciled {id} as {outcome}.',

    serversTitle: 'Servers, Command Policy & Capacity',
    serversSubtitle: 'Inspect configured SSH targets and manage concurrency, command allow/deny rules, Desktop control, and Agent CLIs.',
    sectionTargets: 'Targets',
    sectionCapacity: 'Capacity',
    sectionPolicy: 'Command Policy',
    sectionDesktop: 'Remote Desktop',
    sectionAgentCli: 'Agent CLI',
    registeredTargets: 'Registered targets ({count})',
    noneText: 'none',
    targetDefaultBadge: 'default',
    targetEnabledBadge: 'enabled',
    targetDisabledBadge: 'disabled',
    targetRevisionLabel: 'Revision: {rev}',
    capacityTitle: 'Global & Per-Target Capacity',
    queueCapacity: 'Queue capacity',
    maxConcurrency: 'Max concurrency',
    targetCapacityOverridesTitle: 'Per-Target Overrides (optional; blank inherits global)',
    capacityTargetLabel: '{field} for {target}',
    targetOverrideInherit: 'Inherit global',
    saveCapacity: 'Save capacity',
    capacityUpdated: 'Capacity updated (version {version}).',

    commandPolicyTitle: 'Command Policy',
    commandPolicyRevision: 'Policy revision: {revision}',
    policyTargetRuleLabel: 'Target rule',
    addTargetRule: 'Add rule for {target}',
    removeTargetRule: 'Remove target rule',
    confirmRemoveRule: 'Confirm remove rule',
    cancelAction: 'Cancel',
    policyProfileLabel: 'Profile',
    policyOsLabel: 'OS',
    policySourceContractLabel: 'Source execution contract',
    policyAutoUploads: 'Auto-approve uploads',
    policyAutoDownloads: 'Auto-approve downloads',
    policyAutoSudo: 'Auto-approve sudo',
    policyTestServer: 'Mark as test server',
    policyAllowlistLabel: 'Auto-approved command names (one per line)',
    policyDenylistLabel: 'Always-denied command names (one per line)',
    policyReviewBtn: '1. Preview impact',
    policyReviewSummary: 'Review ready — Added: {added}, Removed: {removed}, Changed: {changed}',
    commandPolicyAdvancedJson: 'Advanced: Raw Command Policy JSON',
    commandPolicyJson: 'Command policy JSON',
    applyJsonToForm: 'Apply JSON to editor',
    acknowledgePolicyChange: 'I reviewed and acknowledge the impact of this policy update',
    savePolicy: '2. Save reviewed policy',
    policySaveHint: 'Complete Step 1 impact preview and check acknowledgement to enable saving.',
    policyReviewFirstError: 'Run impact preview first after editing the policy.',
    commandPolicySaved: 'Command policy saved (revision {revision}).',

    cmdImportTitle: 'Import command names from a command line',
    cmdImportInputLabel: 'Command line to inspect',
    cmdImportHint: 'Paste one single-line command. Only executable names are extracted locally in your browser.',
    cmdImportExtract: 'Extract command names',
    cmdImportClear: 'Clear',
    cmdImportSelectAll: 'Select all',
    cmdImportSelectNone: 'Select none',
    cmdImportAddSelected: 'Add selected to allowlist draft',
    cmdImportCandidatesRegion: 'Command name candidates',
    cmdImportSelectionStatus: 'Selected: {selected} / {total}',
    cmdImportWarning: 'Adding a command name permits any flags/arguments for that executable under auto-approval rules.',
    cmdImportPrivacyNote: 'The raw command line remains in your browser only and is never sent by extracting or selecting.',
    cmdImportBlockedReason: 'In deny list · excluded',
    cmdImportAlreadyAllowedReason: 'Already in allowlist draft',
    cmdImportErrLength: 'Command line must be 32 KiB (32,768 UTF-8 bytes) or less.',
    cmdImportErrNameLen: 'Each extracted POSIX command name must be 80 characters or fewer.',
    cmdImportErrUnsupported: 'Enter one complete single-line command without unsupported dynamic expansions.',
    cmdImportStale: 'Command line changed. Extract command names again.',
    cmdImportMaxItems: 'Each command list supports at most 128 entries.',
    cmdImportAdded: 'Added {count} name(s) to draft. Review and save to apply.',

    desktopPanelTitle: 'Remote Desktop Control',
    desktopUnavailable: 'Remote desktop control is not enabled on this server.',
    desktopTargetLabel: 'Desktop target',
    desktopOpenBtn: 'Open session',
    desktopObserveBtn: 'Refresh frame',
    desktopCloseBtn: 'Close session',
    desktopTextLabel: 'Type text',
    desktopInputLabel: 'Remote desktop text input',
    desktopSendTextBtn: 'Send text',
    desktopAuthValueLabel: 'Credential / password value',
    desktopAuthLabel: 'Remote desktop credential value',
    desktopAuthBtn: 'Send credential',
    desktopSasBtn: 'Send Ctrl+Alt+Del',
    desktopAuthEmptyError: 'Enter a credential value before submitting.',
    desktopSessionState: 'Session {id} · State: {state} · Geometry: {width}x{height} (rev {geo})',
    desktopSessionHeader: 'Session {id} · {state}',
    desktopNoSessionHint: 'Open a session to view the live screen and send keyboard or pointer input.',
    desktopClickHint: 'Click inside the screen image to send pointer click coordinates.',

    agentCliTitle: 'Agent CLI Management',
    agentCliUnavailable: 'Agent CLI management is not enabled on this server.',
    agentCliProvidersLabel: 'Supported providers: {providers}',
    agentCliProviderLabel: 'Provider',
    agentCliLookupKeyLabel: 'Request key lookup',
    agentCliLookupLabel: 'Agent CLI request key',
    agentCliLookupBtn: 'Look up',
    agentCliLoadHistoryBtn: 'Load install history',
    agentCliNoHistory: 'No Agent CLI install records found.',
    agentCliLookupNotFound: 'No Agent CLI operation matched that request key.',
    agentCliEmptyInput: 'Enter a request key to look up.',

    envTitle: 'Bridge Environment',
    envSubtitle: 'Inspect release status, adjust editable environment values, and safely restart the service.',
    envUnavailable: 'Environment file editor is not enabled on this server.',
    envRevision: 'Revision: {revision}',
    envEditableSection: 'Editable Settings',
    envReadonlySection: 'Read-Only / Terminal-Managed Keys',
    unsavedChanges: '{count} unsaved change(s)',
    noChangesToSave: 'Modify at least one field before saving.',
    secretConfigured: 'Secret (configured)',
    secretUnset: 'Secret (unset)',
    terminalOnly: 'Terminal only',
    secretKeepPlaceholder: 'Configured (leave empty to keep existing value)',
    acknowledgeEnvRestart: 'Confirm environment changes and restart impact',
    save: 'Save',
    restart: 'Restart service',
    restartHintAfterSave: 'Settings saved cleanly. Restart the service if edited values require a process reload.',
    restartPolling: 'Waiting for service to come back online...',
    readinessProgress: 'Waiting for service to come back online ({attempt}/{max})...',
    restartTimeout: 'Service did not respond within the expected window. Check status manually or try again.',
    checkReadinessAgain: 'Check again',
    restartOnline: 'Service is back online.',
    versionCardTitle: 'Release Status',
    versionCheckNow: 'Check release status',
    versionCheckedLabel: 'Checked: {time}',

    prefsTitle: 'Preferences',
    prefsSubtitle: 'Customize display language and color theme for this browser.',
    prefsLangLabel: 'Language',
    prefsLangAutoHint: 'Following your browser preference ({detected}).',
    prefsLangManualHint: 'Locked manually to {current} instead of browser auto-detection.',
    prefsThemeLabel: 'Theme',
    themeSystem: 'System default',
    themeLight: 'Light',
    themeDark: 'Dark',

    statePending: 'Pending approval',
    stateQueued: 'Queued',
    stateRunning: 'Running',
    stateCompleted: 'Completed',
    stateFailed: 'Failed',
    stateDenied: 'Denied',
    stateExpired: 'Expired',
    stateUnknown: 'Unknown',
    stateCancelling: 'Cancelling',
    stateCancelled: 'Cancelled',
    stateNeverRan: 'Never ran',

    kindCommand: 'Command',
    kindSource: 'Source',
    kindUpload: 'Upload',
    kindDownload: 'Download',
    kindAgentCli: 'Agent CLI',
    kindDesktop: 'Desktop',
  },
  ko: {
    appTitle: 'Opermand 관리 콘솔',
    skipToContent: '본문으로 바로가기',
    navLabel: '관리 메뉴',
    navWork: '작업',
    navHistory: '처리 이력',
    navServers: '서버 및 정책',
    navDevices: '기기 토큰',
    navReconciliation: '결과 불명 정리',
    navBridge: '환경설정',
    navPreferences: '화면 설정',
    navPendingAria: '작업 (승인 대기 {count}건)',
    navUnknownAria: '결과 불명 정리 ({count}건)',
    signOut: '로그아웃',
    checkUpdates: '업데이트 확인',
    releaseNotes: '릴리즈 노트',
    checkingSession: '세션 확인 중...',
    connectedMode: '연결됨 ({mode})',
    authModeToken: '토큰',
    authModeOidc: 'OIDC',
    notSignedIn: '로그인 필요',
    languageLabel: '언어',
    langAuto: '자동 ({detected})',
    langEn: 'English',
    langKo: '한국어',
    langNameEn: '영어',
    langNameKo: '한국어',
    versionAvailable: 'v{current} → v{latest} 업데이트 가능',
    versionUnavailableCheck: 'v{current} (업데이트 확인 불가)',
    versionUpToDate: 'v{current} (최신 버전)',
    versionUnavailable: '버전 정보 없음',
    reconciliationBannerBlocked: '차단됨: 결과 불명(Unknown) 작업 {count}/{budget}건을 먼저 정리해야 합니다.',
    reconciliationBannerWarn: '주의: 결과 불명(Unknown) 작업 {count}/{budget}건이 대기 중입니다 ({percent}%).',
    reconcileNow: '지금 정리',
    loadingApp: 'Opermand 불러오는 중...',
    loadingData: '데이터를 불러오는 중...',
    sourceCodeLink: '소스 코드 (AGPL-3.0-or-later)',

    signInTitle: 'Opermand 로그인',
    tokenModeHint: '관리자 토큰을 입력해 브라우저 세션을 시작하세요.',
    tokenLabel: '관리자 토큰',
    showToken: '표시',
    hideToken: '숨기기',
    toggleTokenVisibility: '토큰 표시 전환',
    signInBtn: '로그인',
    oidcModeHint: '설정된 OpenID Connect 공급자로 로그인하세요.',
    oidcBtn: 'OIDC로 로그인',
    loginRefused: '인증에 실패했거나 거부되었습니다. 계정 정보를 확인한 뒤 다시 시도해 주세요.',
    signedOutTitle: '로그아웃 완료',
    signedOutText: '관리자 브라우저 세션이 종료되었습니다.',
    signInAgain: '다시 로그인',

    workTitle: '작업 및 승인',
    workSubtitle: '소유자 승인이 필요한 대기 중인 원격 요청을 검토하고 승인 또는 거부합니다.',
    allTargets: '전체 대상',
    refresh: '새로고침',
    autoRefreshLabel: '자동 새로고침 (10초)',
    lastUpdated: '업데이트: {time}',
    metricPending: '승인 대기',
    metricQueued: '실행 대기',
    metricRunning: '실행 중',
    metricCompleted: '완료',
    metricFailed: '실패',
    metricDenied: '거부됨',
    metricUnknown: '결과 불명',
    pendingTitle: '승인 대기',
    viewAllInHistory: '처리 이력에서 전체 보기',
    noPending: '승인 대기 중인 요청이 없습니다.',
    noPendingHint: '소유자 승인이 필요한 새 요청이 들어오면 이곳에 표시됩니다.',
    approve: '승인',
    deny: '거부',
    approveSuccess: '작업 {id} 요청을 승인했습니다.',
    denySuccess: '작업 {id} 요청을 거부했습니다.',
    stepUpRequiredHint: '고위험 작업을 승인하려면 추가 본인 확인(재인증)이 필요합니다.',
    stepUpTokenPlaceholder: '관리자 토큰을 다시 입력하세요',
    stepUpVerifyBtn: '확인 후 재시도',
    stepUpVerified: '재인증이 완료되었습니다. 다시 승인할 수 있습니다.',
    stepUpOidcHint: '고위험 작업을 승인하려면 OIDC 공급자에서 다시 로그인해야 합니다.',
    stepUpOidcAction: 'OIDC 다시 인증',
    closePanel: '닫기',
    copyText: '복사',
    copiedText: '복사됨!',
    copiedToast: '클립보드에 복사했습니다.',
    copyFailed: '이 브라우저 환경에서는 복사에 실패했습니다.',
    inspectSource: '소스 보기',
    sourceDetailTitle: '소스: {id}',
    sourceUnavailable: '(사용 불가)',
    readOutput: '출력 보기',
    loadMoreOutput: '더 불러오기 ({loaded} / {total})',
    outputFormatLabel: '출력 형식',
    outputFormatText: '텍스트',
    outputFormatJson: 'JSON',
    outputEmpty: '(비어 있음)',
    downloadLink: '다운로드 링크 생성',
    downloadCapabilityTitle: '다운로드 링크',
    createdAtLabel: '생성: {time}',
    finishedAtLabel: '종료: {time}',

    historyTitle: '처리 이력',
    historySubtitle: '검색어, 대상 서버, 상태, 로컬 날짜 범위로 과거 실행 이력을 조회합니다.',
    historySearchPlaceholder: 'ID, 대상, 명령어 검색...',
    historySearchLabel: '검색어',
    historyStartDate: '시작일',
    historyEndDate: '종료일',
    invalidDateRange: '시작일은 종료일보다 늦을 수 없습니다.',
    metricsLoadFailed: '요약 지표를 지금 불러오지 못했습니다.',
    clearFilters: '초기화',
    allStates: '전체 상태',
    search: '검색',
    noMatchingHistory: '조건에 맞는 이력이 없습니다.',
    noMatchingHistoryHint: '검색 조건을 초기화하거나 날짜 범위를 넓혀 보세요.',
    colId: 'ID',
    colTarget: '대상',
    colKind: '종류',
    colState: '상태',
    colPreview: '명령어 / 경로',
    colCreated: '생성 시각',
    colAction: '작업',
    inspectDetail: '상세 보기',
    historyDetailTitle: '작업 상세: {id}',
    importToPolicy: '명령 정책으로 가져오기',
    prevPage: '이전 페이지',
    loadNextPage: '다음 페이지 불러오기',
    pageIndicator: '{page}페이지',

    devicesTitle: '기기 토큰',
    devicesSubtitle: '로컬 CLI 및 자동화 클라이언트용 제한된 권한의 회수 가능한 토큰을 발급합니다.',
    devicesGuideTitle: '기기 토큰은 언제·어디에 쓰나요?',
    devicesGuidePurpose: '로컬 PC 클라이언트(opermand-client)나 자동화 스크립트가 관리자 마스터 토큰(BRIDGE_ADMIN_TOKEN)을 PC에 저장하지 않고 Authorization: Bearer pdt1.<id>.<secret> 헤더로 인증할 때 사용합니다.',
    devicesGuideWhen: '웹 콘솔에서 직접 명령을 승인·관리하기만 하신다면 기기 토큰을 발급하지 않으셔도 됩니다.',
    devicesGuideAllowed: '허용 범위: 대상 목록 조회, 파일 업로드·다운로드, 아티팩트 전송, 작업 상태 조회 전용.',
    devicesGuideBlocked: '차단 범위: 명령 승인·거부, 명령 정책·동시성·환경설정 변경, 유지보수 API, 기기 토큰 발급·회수는 절대 불가.',
    deviceName: '기기 이름',
    deviceNamePlaceholder: 'workstation-laptop',
    issueDevice: '기기 토큰 발급',
    copyDeviceTokenOnce: '지금 바로 이 기기 토큰을 복사하세요. 다시 표시되지 않습니다:',
    copyToken: '토큰 복사',
    issuedDevicesTitle: '발급된 기기 목록',
    noDevices: '발급된 기기 토큰이 없습니다.',
    noDevicesHint: '워크스테이션이나 CI 클라이언트를 연결하려면 위에서 토큰을 발급하세요.',
    colName: '이름',
    colStatus: '상태',
    colActions: '작업',
    deviceRevokedStatus: '회수됨 ({time})',
    deviceActiveStatus: '활성',
    revoke: '회수',
    deviceRevokedSuccess: '기기 토큰 {name} 회수를 완료했습니다.',

    reconciliationTitle: '결과 불명(Unknown) 작업 정리',
    reconciliationSubtitle: '명령 실행 중 SSH 연결이 끊기거나 비정상 종료되어 원격 완료 여부를 확정할 수 없을 때만 표시되며, 재실행 없이 최종 상태를 확정합니다.',
    reconciliationSummary: '결과 불명 작업: {count} / {budget}{saturatedSuffix}',
    reconciliationSaturatedSuffix: ' (차단됨 / 허용 한도 도달)',
    noPendingReconciliation: '정리 대기 중인 작업이 없습니다.',
    colOperationId: '작업 ID',
    colFinished: '종료 시각',
    reconcileCompleted: '완료로 정리',
    reconcileFailed: '실패로 정리',
    reconcileNeverRan: '미실행으로 정리',
    reconcileConfirmDetail: '작업 {id} 상태를 "{outcome}"(으)로 정리하시겠습니까? 원격 명령은 다시 실행되지 않습니다.',
    reconcileSuccess: '작업 {id} 상태를 {outcome} 항목으로 정리했습니다.',

    serversTitle: '서버 · 명령 정책 · 용량',
    serversSubtitle: '등록된 SSH 대상을 확인하고 동시성, 명령 허용/거부 정책, 원격 데스크톱, Agent CLI를 관리합니다.',
    sectionTargets: '대상 서버',
    sectionCapacity: '동시성·용량',
    sectionPolicy: '명령 정책',
    sectionDesktop: '원격 데스크톱',
    sectionAgentCli: '에이전트 CLI',
    registeredTargets: '등록된 대상 ({count})',
    noneText: '없음',
    targetDefaultBadge: '기본값',
    targetEnabledBadge: '활성',
    targetDisabledBadge: '비활성',
    targetRevisionLabel: '리비전: {rev}',
    capacityTitle: '전역 및 대상별 동시성 · 대기열 용량',
    queueCapacity: '대기열 용량',
    maxConcurrency: '최대 동시 실행 수',
    targetCapacityOverridesTitle: '대상별 재정의 (비워 두면 전역 설정 상속)',
    capacityTargetLabel: '{target}의 {field}',
    targetOverrideInherit: '전역 상속',
    saveCapacity: '용량 저장',
    capacityUpdated: '용량이 저장되었습니다 (버전 {version}).',

    commandPolicyTitle: '명령 정책',
    commandPolicyRevision: '정책 리비전: {revision}',
    policyTargetRuleLabel: '대상 규칙',
    addTargetRule: '{target} 규칙 추가',
    removeTargetRule: '대상 규칙 제거',
    confirmRemoveRule: '규칙 삭제 확인',
    cancelAction: '취소',
    policyProfileLabel: '프로필',
    policyOsLabel: '운영체제',
    policySourceContractLabel: '소스 실행 계약',
    policyAutoUploads: '업로드 자동 승인',
    policyAutoDownloads: '다운로드 자동 승인',
    policyAutoSudo: 'sudo 자동 승인',
    policyTestServer: '테스트 서버 표시',
    policyAllowlistLabel: '자동 승인 명령 이름 (줄당 하나)',
    policyDenylistLabel: '항상 거부 명령 이름 (줄당 하나)',
    policyReviewBtn: '1. 변경 영향 미리보기',
    policyReviewSummary: '검토 완료 — 추가: {added}, 제거: {removed}, 변경: {changed}',
    commandPolicyAdvancedJson: '고급: 원본 명령 정책 JSON 편집',
    commandPolicyJson: '명령 정책 JSON',
    applyJsonToForm: 'JSON을 편집기에 반영',
    acknowledgePolicyChange: '정책 변경 영향을 확인하고 적용에 동의합니다',
    savePolicy: '2. 검토된 정책 저장',
    policySaveHint: '1단계 영향 미리보기와 확인 체크를 완료하면 저장할 수 있습니다.',
    policyReviewFirstError: '정책을 수정한 뒤 먼저 영향 미리보기를 실행해 주세요.',
    commandPolicySaved: '명령 정책이 저장되었습니다 (리비전 {revision}).',

    cmdImportTitle: '명령줄에서 이름 가져오기',
    cmdImportInputLabel: '분석할 명령줄',
    cmdImportHint: '한 줄의 명령을 붙여넣으세요. 실행하지 않고 브라우저 내부에서만 실행 파일 이름을 추출합니다.',
    cmdImportExtract: '명령 이름 추출',
    cmdImportClear: '입력 지우기',
    cmdImportSelectAll: '전체 선택',
    cmdImportSelectNone: '선택 해제',
    cmdImportAddSelected: '선택한 이름을 허용 초안에 추가',
    cmdImportCandidatesRegion: '명령 이름 후보',
    cmdImportSelectionStatus: '선택한 이름: {selected} / {total}',
    cmdImportWarning: '등록하면 이 이름의 모든 옵션·인자도 자동 승인 규칙 아래 허용됩니다.',
    cmdImportPrivacyNote: '명령줄 원문은 이 브라우저에만 머무르며 추출·선택만으로 서버에 전송되지 않습니다.',
    cmdImportBlockedReason: '거부 목록에 있음 · 제외',
    cmdImportAlreadyAllowedReason: '이미 허용 초안에 있음',
    cmdImportErrLength: '명령줄은 UTF-8 기준 32KiB(32,768바이트) 이하로 입력하세요.',
    cmdImportErrNameLen: 'POSIX 명령 이름은 80자 이하여야 합니다.',
    cmdImportErrUnsupported: '동적 치환이나 미지원 구문이 없는 한 줄의 완전한 명령을 입력하세요.',
    cmdImportStale: '원문이 바뀌었습니다. 이름을 다시 추출하세요.',
    cmdImportMaxItems: '각 명령 목록은 최대 128개까지 등록할 수 있습니다.',
    cmdImportAdded: '초안에 이름 {count}개를 추가했습니다. 영향 검토·저장 전에는 적용되지 않습니다.',

    desktopPanelTitle: '원격 데스크톱 제어',
    desktopUnavailable: '이 서버에는 원격 데스크톱 제어가 활성화되어 있지 않습니다.',
    desktopTargetLabel: '데스크톱 대상',
    desktopOpenBtn: '세션 열기',
    desktopObserveBtn: '화면 새로고침',
    desktopCloseBtn: '세션 닫기',
    desktopTextLabel: '텍스트 입력',
    desktopInputLabel: '원격 데스크톱 텍스트 입력',
    desktopSendTextBtn: '텍스트 전송',
    desktopAuthValueLabel: '자격 증명 / 비밀번호 값',
    desktopAuthLabel: '원격 데스크톱 자격 증명 입력',
    desktopAuthBtn: '자격 증명 전송',
    desktopSasBtn: 'Ctrl+Alt+Del 전송',
    desktopAuthEmptyError: '전송할 자격 증명 값을 입력해 주세요.',
    desktopSessionState: '세션 {id} · 상태: {state} · 해상도: {width}x{height} (rev {geo})',
    desktopSessionHeader: '세션 {id} · {state}',
    desktopNoSessionHint: '세션을 열면 원격 화면이 표시되며 마우스·키보드 입력을 보낼 수 있습니다.',
    desktopClickHint: '화면 이미지를 클릭하면 해당 좌표로 마우스 클릭 입력을 전송합니다.',

    agentCliTitle: '에이전트 CLI 관리',
    agentCliUnavailable: '이 서버에는 에이전트 CLI 관리가 활성화되어 있지 않습니다.',
    agentCliProvidersLabel: '지원 공급자: {providers}',
    agentCliProviderLabel: '공급자',
    agentCliLookupKeyLabel: '요청 키 조회',
    agentCliLookupLabel: '에이전트 CLI 요청 키',
    agentCliLookupBtn: '조회',
    agentCliLoadHistoryBtn: '설치 이력 불러오기',
    agentCliNoHistory: '기록된 에이전트 CLI 설치 이력이 없습니다.',
    agentCliLookupNotFound: '일치하는 에이전트 CLI 요청을 찾을 수 없습니다.',
    agentCliEmptyInput: '조회할 요청 키를 입력해 주세요.',

    envTitle: '브리지 환경설정 및 런타임',
    envSubtitle: '릴리즈 버전을 확인하고 편집 가능한 환경변수를 변경하거나 서비스를 안전하게 재시작합니다.',
    envUnavailable: '이 서버에는 환경설정 편집기가 활성화되어 있지 않습니다.',
    envRevision: '리비전: {revision}',
    envEditableSection: '편집 가능한 설정',
    envReadonlySection: '읽기 전용 · 터미널 관리 키',
    unsavedChanges: '저장되지 않은 변경 {count}건',
    noChangesToSave: '저장하기 전에 최소 한 개 이상의 값을 변경해 주세요.',
    secretConfigured: '비밀값 (설정됨)',
    secretUnset: '비밀값 (미설정)',
    terminalOnly: '터미널 전용',
    secretKeepPlaceholder: '설정됨 (기존 값을 유지하려면 비워 두세요)',
    acknowledgeEnvRestart: '환경설정 변경 및 서비스 재시작 영향 확인',
    save: '저장',
    restart: '서비스 재시작',
    restartHintAfterSave: '환경설정이 저장되었습니다. 프로세스 재시작이 필요한 항목이라면 아래에서 서비스를 재시작하세요.',
    restartPolling: '서비스가 다시 온라인 상태가 되기를 기다리는 중...',
    readinessProgress: '서비스가 다시 온라인 상태가 되기를 기다리는 중 ({attempt}/{max})...',
    restartTimeout: '예상 시간 안에 서비스 응답이 돌아오지 않았습니다. 상태를 직접 확인하거나 다시 확인해 주세요.',
    checkReadinessAgain: '다시 확인',
    restartOnline: '서비스가 정상 재기동되었습니다.',
    versionCardTitle: '릴리즈 상태',
    versionCheckNow: '릴리즈 상태 지금 확인',
    versionCheckedLabel: '확인 시각: {time}',

    prefsTitle: '화면 설정',
    prefsSubtitle: '이 브라우저에 적용할 표시 언어와 색상 테마를 설정합니다.',
    prefsLangLabel: '언어',
    prefsLangAutoHint: '브라우저 언어 설정에 따라 현재 {detected}가 자동 적용되고 있습니다.',
    prefsLangManualHint: '브라우저 자동 감지 대신 현재 {current}로 고정되어 있습니다.',
    prefsThemeLabel: '테마',
    themeSystem: '시스템 기본값',
    themeLight: '라이트',
    themeDark: '다크',

    statePending: '승인 대기',
    stateQueued: '실행 대기',
    stateRunning: '실행 중',
    stateCompleted: '완료',
    stateFailed: '실패',
    stateDenied: '거부됨',
    stateExpired: '만료됨',
    stateUnknown: '결과 불명',
    stateCancelling: '취소 중',
    stateCancelled: '취소됨',
    stateNeverRan: '미실행',

    kindCommand: '명령 실행',
    kindSource: '소스 실행',
    kindUpload: '업로드',
    kindDownload: '다운로드',
    kindAgentCli: '에이전트 CLI',
    kindDesktop: '데스크톱',
  },
};

const STATE_KEY_MAP = {
  pending: 'statePending',
  queued: 'stateQueued',
  running: 'stateRunning',
  completed: 'stateCompleted',
  failed: 'stateFailed',
  denied: 'stateDenied',
  expired: 'stateExpired',
  unknown: 'stateUnknown',
  cancelling: 'stateCancelling',
  cancelled: 'stateCancelled',
  never_ran: 'stateNeverRan',
};

const KIND_KEY_MAP = {
  command: 'kindCommand',
  source: 'kindSource',
  upload: 'kindUpload',
  download: 'kindDownload',
  'agent-cli': 'kindAgentCli',
  desktop: 'kindDesktop',
};

function normalizeLocaleTag(tag) {
  if (typeof tag !== 'string') {
    return null;
  }
  const lower = tag.trim().toLowerCase();
  if (lower === 'ko' || lower.startsWith('ko-')) {
    return 'ko';
  }
  if (lower === 'en' || lower.startsWith('en-')) {
    return 'en';
  }
  return null;
}

export function detectBrowserLang(nav = globalThis.navigator) {
  const candidates = [];
  if (Array.isArray(nav?.languages)) {
    candidates.push(...nav.languages);
  }
  if (typeof nav?.language === 'string') {
    candidates.push(nav.language);
  }
  for (const tag of candidates) {
    const matched = normalizeLocaleTag(tag);
    if (matched) {
      return matched;
    }
  }
  return 'en';
}

export function getLangPreference(storage = globalThis.localStorage) {
  try {
    const stored = storage?.getItem?.(LANG_STORAGE_KEY);
    if (stored === 'ko' || stored === 'en') {
      return stored;
    }
  } catch {
    // Ignore storage access errors in restricted browser contexts.
  }
  return 'auto';
}

export function setLangPreference(pref, storage = globalThis.localStorage) {
  try {
    if (pref === 'ko' || pref === 'en') {
      storage?.setItem?.(LANG_STORAGE_KEY, pref);
    } else {
      storage?.removeItem?.(LANG_STORAGE_KEY);
    }
  } catch {
    // Ignore storage access errors in restricted browser contexts.
  }
}

export function getLang(storage = globalThis.localStorage, nav = globalThis.navigator) {
  const pref = getLangPreference(storage);
  if (pref === 'ko' || pref === 'en') {
    return pref;
  }
  return detectBrowserLang(nav);
}

export function getFormatLocale(lang = getLang()) {
  return lang === 'ko' ? 'ko-KR' : 'en-US';
}

export function t(key, params = {}, lang = getLang()) {
  if (typeof key !== 'string') {
    return '';
  }
  const dict = STRINGS[lang];
  const template = (dict && Object.hasOwn(dict, key))
    ? dict[key]
    : (Object.hasOwn(STRINGS.en, key) ? STRINGS.en[key] : key);
  const safeParams = params && typeof params === 'object' ? params : {};
  return String(template).replace(/\{([A-Za-z0-9_]+)\}/g, (match, name) => (
    Object.hasOwn(safeParams, name) ? String(safeParams[name]) : match
  ));
}

export function formatNumber(value, lang = getLang()) {
  const num = Number(value);
  if (!Number.isFinite(num)) {
    return String(value ?? 0);
  }
  return new Intl.NumberFormat(getFormatLocale(lang)).format(num);
}

export function formatDateTime(ms, lang = getLang()) {
  if (!ms) {
    return '—';
  }
  const date = new Date(ms);
  if (Number.isNaN(date.getTime())) {
    return '—';
  }
  return date.toLocaleString(getFormatLocale(lang));
}

export function formatTime(ms, lang = getLang()) {
  return formatDateTime(ms, lang);
}

export function formatBytes(bytes, lang = getLang()) {
  const value = Number(bytes);
  if (!Number.isFinite(value) || value < 0) {
    return '—';
  }
  if (value < 1024) {
    return `${formatNumber(value, lang)} B`;
  }
  if (value < 1024 * 1024) {
    return `${new Intl.NumberFormat(getFormatLocale(lang), { maximumFractionDigits: 1 }).format(value / 1024)} KiB`;
  }
  return `${new Intl.NumberFormat(getFormatLocale(lang), { maximumFractionDigits: 2 }).format(value / (1024 * 1024))} MiB`;
}

export function formatOpState(state, lang = getLang()) {
  const key = Object.hasOwn(STATE_KEY_MAP, state) ? STATE_KEY_MAP[state] : null;
  return key ? t(key, {}, lang) : (state ?? '');
}

export function formatOpKind(kind, lang = getLang()) {
  const key = Object.hasOwn(KIND_KEY_MAP, kind) ? KIND_KEY_MAP[kind] : null;
  return key ? t(key, {}, lang) : (kind ?? '');
}
