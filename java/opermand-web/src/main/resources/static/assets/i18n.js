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
    signOut: 'Sign out',
    checkUpdates: 'Check updates',
    releaseNotes: 'Release notes',
    checkingSession: 'Checking session...',
    connectedMode: 'Connected ({mode})',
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
    sourceCodeLink: 'Source code (AGPL-3.0-or-later)',

    signInTitle: 'Sign in to Opermand',
    tokenModeHint: 'Enter your administrator token to open a browser session.',
    tokenLabel: 'Administrator token',
    signInBtn: 'Sign in',
    oidcModeHint: 'Authenticate with your configured OpenID Connect provider.',
    oidcBtn: 'Sign in with OIDC',
    loginRefused: 'Authentication failed or was refused. Please verify your account and try again.',
    signedOutTitle: 'Signed out',
    signedOutText: 'Your administrator browser session has ended.',
    signInAgain: 'Sign in again',

    workTitle: 'Operations & Approvals',
    allTargets: 'All targets',
    refresh: 'Refresh',
    metricPending: 'Pending',
    metricQueued: 'Queued',
    metricRunning: 'Running',
    metricCompleted: 'Completed',
    metricFailed: 'Failed',
    metricUnknown: 'Unknown',
    pendingTitle: 'Pending Approvals',
    requestsTitle: 'Recent Requests',
    targetsTitle: 'Targets',
    noPending: 'No pending approvals.',
    noRequests: 'No requests recorded.',
    approve: 'Approve',
    deny: 'Deny',
    inspectSource: 'Inspect source',
    sourceDetailTitle: 'Source: {id}',
    sourceUnavailable: '(unavailable)',
    readOutput: 'Read output',
    outputDetailTitle: 'Output: {id}',
    outputEmpty: '(empty)',
    downloadLink: 'Get download link',
    downloadCapabilityTitle: 'Download Capability Link',

    historyTitle: 'Operation History',
    historySearchPlaceholder: 'Search id, target, command...',
    allStates: 'All states',
    search: 'Search',
    noMatchingHistory: 'No matching history entries.',
    colId: 'ID',
    colTarget: 'Target',
    colKind: 'Kind',
    colState: 'State',
    colCreated: 'Created',
    loadNextPage: 'Load next page',

    devicesTitle: 'Device Tokens',
    deviceName: 'Device name',
    deviceNamePlaceholder: 'workstation-laptop',
    issueDevice: 'Issue device token',
    copyDeviceTokenOnce: 'Copy this device token now — it will never be shown again:',
    issuedDevicesTitle: 'Issued Devices',
    noDevices: 'No device tokens issued.',
    colName: 'Name',
    colStatus: 'Status',
    colAction: 'Action',
    deviceRevokedStatus: 'Revoked ({time})',
    deviceActiveStatus: 'Active',
    revoke: 'Revoke',

    reconciliationTitle: 'Unknown Operations Reconciliation',
    reconciliationSummary: 'Unknown operations: {count} / {budget}{saturatedSuffix}',
    reconciliationSaturatedSuffix: ' (BLOCKED / SATURATED)',
    noPendingReconciliation: 'No operations awaiting reconciliation.',
    colOperationId: 'Operation ID',
    colFinished: 'Finished',
    colActions: 'Actions',
    reconcileCompleted: 'Confirm completed',
    reconcileFailed: 'Mark failed',
    reconcileNeverRan: 'Mark never ran',
    reconcileConfirm: 'Confirm reconciling this operation? No remote command will be re-executed.',
    reconcileSuccess: 'Reconciled {id} as {outcome}.',

    serversTitle: 'Servers, Command Policy & Capacity',
    registeredTargets: 'Registered targets ({count}): {list}',
    noneText: 'none',
    capacityTitle: 'Capacity',
    queueCapacity: 'Queue capacity',
    maxConcurrency: 'Max concurrency',
    saveCapacity: 'Save capacity',
    capacityUpdated: 'Capacity updated (version {version}).',
    commandPolicyTitle: 'Command Policy',
    commandPolicyJson: 'Command policy JSON',
    acknowledgePolicyChange: 'Acknowledge policy change',
    savePolicy: 'Review & save policy',
    commandPolicySaved: 'Command policy saved (revision {revision}).',

    envTitle: 'Bridge Environment Editor',
    envUnavailable: 'Environment editor is not configured on this server.',
    envRevision: 'Revision: {revision}',
    secretConfigured: 'secret (configured)',
    secretUnset: 'secret (unset)',
    terminalOnly: 'terminal-only',
    secretKeepPlaceholder: 'Configured (leave blank to keep)',
    acknowledgeEnvRestart: 'Acknowledge environment change / restart impact',
    save: 'Save',
    restart: 'Restart service',

    prefsTitle: 'Browser Preferences',
    prefsLangLabel: 'Language',
    prefsLangAutoHint: 'Currently using {detected} based on your browser language settings.',
    prefsLangManualHint: 'Overriding browser language detection with {current}.',
    prefsThemeLabel: 'Theme',
    themeSystem: 'System default',
    themeLight: 'Light',
    themeDark: 'Dark',

    statePending: 'Pending',
    stateQueued: 'Queued',
    stateRunning: 'Running',
    stateCompleted: 'Completed',
    stateFailed: 'Failed',
    stateDenied: 'Denied',
    stateExpired: 'Expired',
    stateUnknown: 'Unknown',
    stateCancelling: 'Cancelling',
    stateCancelled: 'Cancelled',

    kindCommand: 'Command',
    kindSource: 'Source',
    kindUpload: 'Upload',
    kindDownload: 'Download',
    kindAgentCli: 'Agent CLI',
    kindDesktop: 'Desktop',
  },
  ko: {
    appTitle: 'Opermand 관리 콘솔',
    skipToContent: '본문으로 건너뛰기',
    navLabel: '관리 메뉴 탐색',
    navWork: '작업',
    navHistory: '처리 이력',
    navServers: '서버 및 정책',
    navDevices: '기기 토큰',
    navReconciliation: '불명 작업 정리',
    navBridge: '환경 설정',
    navPreferences: '화면 설정',
    signOut: '로그아웃',
    checkUpdates: '업데이트 확인',
    releaseNotes: '릴리즈 노트',
    checkingSession: '세션 확인 중...',
    connectedMode: '연결됨 ({mode})',
    notSignedIn: '로그인되지 않음',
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
    reconciliationBannerBlocked: '차단됨: 결과 불명 작업 {count}/{budget}건의 정리가 필요합니다.',
    reconciliationBannerWarn: '주의: 결과 불명 작업 {count}/{budget}건(허용치의 {percent}%).',
    reconcileNow: '지금 정리하기',
    loadingApp: 'Opermand를 불러오는 중...',
    sourceCodeLink: '소스 코드 (AGPL-3.0-or-later)',

    signInTitle: 'Opermand 로그인',
    tokenModeHint: '관리자 토큰을 입력해 브라우저 세션을 시작하세요.',
    tokenLabel: '관리자 토큰',
    signInBtn: '로그인',
    oidcModeHint: '설정된 OpenID Connect(OIDC) 공급자로 인증하세요.',
    oidcBtn: 'OIDC로 로그인',
    loginRefused: '인증에 실패했거나 거절되었습니다. 계정을 확인한 뒤 다시 시도해 주세요.',
    signedOutTitle: '로그아웃되었습니다',
    signedOutText: '관리자 브라우저 세션이 종료되었습니다.',
    signInAgain: '다시 로그인',

    workTitle: '작업 및 승인',
    allTargets: '전체 대상',
    refresh: '새로고침',
    metricPending: '승인 대기',
    metricQueued: '대기열',
    metricRunning: '실행 중',
    metricCompleted: '완료',
    metricFailed: '실패',
    metricUnknown: '결과 불명',
    pendingTitle: '승인 대기',
    requestsTitle: '최근 요청',
    targetsTitle: '대상 서버',
    noPending: '승인 대기 중인 요청이 없습니다.',
    noRequests: '기록된 요청이 없습니다.',
    approve: '승인',
    deny: '거부',
    inspectSource: '소스 보기',
    sourceDetailTitle: '소스: {id}',
    sourceUnavailable: '(사용 불가)',
    readOutput: '출력 보기',
    outputDetailTitle: '출력: {id}',
    outputEmpty: '(비어 있음)',
    downloadLink: '다운로드 링크',
    downloadCapabilityTitle: '다운로드 링크',

    historyTitle: '처리 이력',
    historySearchPlaceholder: 'ID, 대상, 명령어 검색...',
    allStates: '전체 상태',
    search: '검색',
    noMatchingHistory: '조건에 맞는 이력이 없습니다.',
    colId: 'ID',
    colTarget: '대상',
    colKind: '종류',
    colState: '상태',
    colCreated: '생성 시각',
    loadNextPage: '다음 페이지 불러오기',

    devicesTitle: '기기 토큰',
    deviceName: '기기 이름',
    deviceNamePlaceholder: 'workstation-laptop',
    issueDevice: '기기 토큰 발급',
    copyDeviceTokenOnce: '지금 바로 이 기기 토큰을 복사하세요. 다시 표시되지 않습니다:',
    issuedDevicesTitle: '발급된 기기 목록',
    noDevices: '발급된 기기 토큰이 없습니다.',
    colName: '이름',
    colStatus: '상태',
    colAction: '작업',
    deviceRevokedStatus: '회수됨 ({time})',
    deviceActiveStatus: '활성',
    revoke: '회수',

    reconciliationTitle: '결과 불명(Unknown) 작업 정리',
    reconciliationSummary: '결과 불명 작업: {count} / {budget}{saturatedSuffix}',
    reconciliationSaturatedSuffix: ' (차단됨 / 허용 한도 도달)',
    noPendingReconciliation: '정리 대기 중인 작업이 없습니다.',
    colOperationId: '작업 ID',
    colFinished: '종료 시각',
    colActions: '정리 작업',
    reconcileCompleted: '완료로 정리',
    reconcileFailed: '실패로 정리',
    reconcileNeverRan: '미실행으로 정리',
    reconcileConfirm: '이 작업을 정리하시겠습니까? 원격 명령은 다시 실행되지 않습니다.',
    reconcileSuccess: '작업 {id}을(를) {outcome} 상태로 정리했습니다.',

    serversTitle: '서버 · 명령 정책 · 용량',
    registeredTargets: '등록된 대상 ({count}): {list}',
    noneText: '없음',
    capacityTitle: '동시성 및 대기열 용량',
    queueCapacity: '대기열 용량',
    maxConcurrency: '최대 동시 실행 수',
    saveCapacity: '용량 저장',
    capacityUpdated: '용량이 저장되었습니다 (버전 {version}).',
    commandPolicyTitle: '명령 정책',
    commandPolicyJson: '명령 정책 JSON',
    acknowledgePolicyChange: '정책 변경 영향 확인',
    savePolicy: '정책 검토 및 저장',
    commandPolicySaved: '명령 정책이 저장되었습니다 (리비전 {revision}).',

    envTitle: '중계기 환경설정 편집기',
    envUnavailable: '이 서버에는 환경설정 편집기가 활성화되어 있지 않습니다.',
    envRevision: '리비전: {revision}',
    secretConfigured: '비밀값 (설정됨)',
    secretUnset: '비밀값 (미설정)',
    terminalOnly: '터미널 전용',
    secretKeepPlaceholder: '설정됨 (기존 값을 유지하려면 비워 두세요)',
    acknowledgeEnvRestart: '환경설정 변경 및 서비스 재시작 영향 확인',
    save: '저장',
    restart: '서비스 재시작',

    prefsTitle: '화면 설정',
    prefsLangLabel: '언어',
    prefsLangAutoHint: '브라우저 언어 설정에 따라 현재 {detected}가 자동 적용되고 있습니다.',
    prefsLangManualHint: '브라우저 자동 감지 대신 현재 {current}로 고정되어 있습니다.',
    prefsThemeLabel: '테마',
    themeSystem: '시스템 기본값',
    themeLight: '라이트',
    themeDark: '다크',

    statePending: '승인 대기',
    stateQueued: '대기열',
    stateRunning: '실행 중',
    stateCompleted: '완료',
    stateFailed: '실패',
    stateDenied: '거부됨',
    stateExpired: '만료됨',
    stateUnknown: '결과 불명',
    stateCancelling: '취소 중',
    stateCancelled: '취소됨',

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

export function t(key, params = {}, lang = getLang()) {
  const template = STRINGS[lang]?.[key] ?? STRINGS.en[key] ?? key;
  return template.replace(/\{([A-Za-z0-9_]+)\}/g, (match, name) => (
    Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : match
  ));
}

export function formatTime(ms, lang = getLang()) {
  if (!ms) {
    return '—';
  }
  return new Date(ms).toLocaleString(lang === 'ko' ? 'ko-KR' : 'en-US');
}

export function formatOpState(state, lang = getLang()) {
  const key = STATE_KEY_MAP[state];
  return key ? t(key, {}, lang) : (state ?? '');
}

export function formatOpKind(kind, lang = getLang()) {
  const key = KIND_KEY_MAP[kind];
  return key ? t(key, {}, lang) : (kind ?? '');
}
