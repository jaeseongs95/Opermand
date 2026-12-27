export function initCard(env = globalThis) {
  const win = env.window ?? env;
  const doc = env.document ?? win.document;
  const nav = env.navigator ?? win.navigator ?? { language: 'en' };
  const cryptoRef = env.crypto ?? globalThis.crypto;
  const Uint8ArrayRef = env.Uint8Array ?? globalThis.Uint8Array;
  const btoaRef = env.btoa ?? globalThis.btoa;
  const URLRef = env.URL ?? globalThis.URL;
  const TextEncoderRef = env.TextEncoder ?? globalThis.TextEncoder;
  const consoleRef = env.console ?? globalThis.console;
  const setTimeoutRef = env.setTimeout ?? globalThis.setTimeout;
  const clearTimeoutRef = env.clearTimeout ?? globalThis.clearTimeout;
  const setIntervalRef = env.setInterval ?? globalThis.setInterval;
  const clearIntervalRef = env.clearInterval ?? globalThis.clearInterval;

  const DICT = {
    en: {
      titleApproval: 'SSH Approval & Request',
      titleTransfer: 'File Transfer',
      titleProbe: 'MCP UI Bridge Check',
      introApproval: 'Review request details before approving or inspecting results.',
      introTransfer: 'Choose a local file to upload directly to the remote target.',
      introProbe: 'Interactive host rendering status for Opermand MCP Apps.',
      footerNote: 'Actions execute with owner-scoped tickets only.',
      connecting: 'Waiting for request...',
      ready: 'Ready',
      uiDisabled: 'Interactive UI controls are currently disabled.',
      approve: 'Approve',
      deny: 'Deny',
      readOutput: 'Read Output',
      nextPage: 'Next Page',
      outputFormatLabel: 'Output format',
      languageLabel: 'Language',
      formatText: 'Text',
      formatJson: 'JSON',
      downloadFile: 'Prepare Download',
      openDownloadUrl: 'Download URL ready',
      chooseFile: 'Select file',
      startUpload: 'Upload File',
      hashing: 'Computing SHA-256...',
      uploading: 'Uploading ({pct}%)...',
      uploadDone: 'Upload staged cleanly.',
      fileSelectionReset: 'Transfer options changed; please select the file again.',
      probePublic: 'Public Marker',
      probePrivate: 'Private Marker',
      probeWebUrl: 'Admin Origin',
      yes: 'Yes',
      no: 'No',
      fieldId: 'Request ID',
      fieldKind: 'Kind',
      fieldTarget: 'Target',
      fieldProfile: 'Profile',
      fieldPath: 'Remote Path',
      fieldFile: 'File Name',
      fieldSize: 'Size',
      fieldDigest: 'SHA-256',
      fieldElevate: 'Elevate',
      fieldOverwrite: 'Overwrite',
      fieldMaxBytes: 'Max Size',
      fieldDirection: 'Direction',
      sectionCommand: 'Command',
      sectionOutput: 'Output ({bytes} bytes)',
      errFileTooLarge: 'Selected file exceeds maximum allowed bytes ({max}).',
      errNoFile: 'Select a file first.',
      errNoCrypto: 'WebCrypto SHA-256 is unavailable in this iframe.',
      errUploadBeginInvalid: 'Upload initialization response was incomplete.',
      errCall: 'Operation request was refused or expired.',
      errPoll: 'Live status refresh stopped due to a connection or ticket error.',
      errOpenLink: 'Could not open the download link automatically',
      errInvalidUrl: 'Download link URL is not valid.',
      errNoHost: 'No MCP host parent frame.',
      errTimeout: 'MCP host request timed out.',
      kindCommand: 'Command',
      kindSource: 'Source',
      kindUpload: 'Upload',
      kindDownload: 'Download',
      statePending: 'Pending approval',
      stateQueued: 'Queued',
      stateStarting: 'Starting',
      stateRunning: 'Running',
      stateTerminating: 'Terminating',
      stateCompleted: 'Completed',
      stateFailed: 'Failed',
      stateDenied: 'Denied',
      stateExpired: 'Expired',
      stateCancelled: 'Cancelled',
      stateUnknown: 'Unknown',
    },
    ko: {
      titleApproval: 'SSH 승인 및 요청 상세',
      titleTransfer: '파일 전송',
      titleProbe: 'MCP UI 연결 점검',
      introApproval: '세부 내용을 확인한 뒤 승인·거부하거나 결과를 조회하세요.',
      introTransfer: '원격 대상 경로로 직접 업로드할 로컬 파일을 선택하세요.',
      introProbe: 'Opermand MCP Apps 호스트 카드 렌더링 상태를 표시합니다.',
      footerNote: '모든 조작은 소유자 전용 서명 티켓으로만 처리됩니다.',
      connecting: '요청 데이터 대기 중...',
      ready: '준비됨',
      uiDisabled: '현재 대화형 UI 제어가 비활성화되어 있습니다.',
      approve: '승인',
      deny: '거부',
      readOutput: '출력 읽기',
      nextPage: '다음 페이지',
      outputFormatLabel: '출력 형식',
      languageLabel: '언어',
      formatText: '텍스트',
      formatJson: 'JSON',
      downloadFile: '다운로드 링크 생성',
      openDownloadUrl: '다운로드 URL 준비됨',
      chooseFile: '파일 선택',
      startUpload: '업로드 시작',
      hashing: 'SHA-256 계산 중...',
      uploading: '업로드 중 ({pct}%)...',
      uploadDone: '업로드 스테이징 완료.',
      fileSelectionReset: '전송 옵션이 변경되어 선택한 파일을 초기화했습니다. 파일을 다시 선택해 주세요.',
      probePublic: '공개 마커',
      probePrivate: '비공개 마커',
      probeWebUrl: '관리 콘솔 Origin',
      yes: '예',
      no: '아니오',
      fieldId: '요청 ID',
      fieldKind: '유형',
      fieldTarget: '대상',
      fieldProfile: '프로필',
      fieldPath: '원격 경로',
      fieldFile: '파일명',
      fieldSize: '크기',
      fieldDigest: 'SHA-256',
      fieldElevate: '권한 상승',
      fieldOverwrite: '덮어쓰기',
      fieldMaxBytes: '최대 크기',
      fieldDirection: '전송 방향',
      sectionCommand: '실행 명령',
      sectionOutput: '실행 출력 ({bytes}바이트)',
      errFileTooLarge: '선택한 파일이 최대 허용 크기({max})를 초과합니다.',
      errNoFile: '먼저 파일을 선택하세요.',
      errNoCrypto: '이 환경에서는 WebCrypto SHA-256을 사용할 수 없습니다.',
      errUploadBeginInvalid: '업로드 초기화 응답이 올바르지 않습니다.',
      errCall: '요청이 거부되었거나 티켓이 만료되었습니다.',
      errPoll: '연결 또는 티켓 오류로 실시간 상태 새로고침이 중단되었습니다.',
      errOpenLink: '다운로드 링크를 자동으로 열지 못했습니다',
      errInvalidUrl: '다운로드 링크 URL이 올바르지 않습니다.',
      errNoHost: 'MCP 호스트 상위 프레임이 없습니다.',
      errTimeout: 'MCP 호스트 요청 시간이 초과되었습니다.',
      kindCommand: '명령 실행',
      kindSource: '소스 실행',
      kindUpload: '업로드',
      kindDownload: '다운로드',
      statePending: '승인 대기',
      stateQueued: '대기열',
      stateStarting: '시작 중',
      stateRunning: '실행 중',
      stateTerminating: '종료 중',
      stateCompleted: '완료',
      stateFailed: '실패',
      stateDenied: '거부됨',
      stateExpired: '만료됨',
      stateCancelled: '취소됨',
      stateUnknown: '상태 불명',
    }
  };

  const CARD_LOCALE = Object.freeze({ EN: 'en', KO: 'ko' });
  const CARD_MODE = Object.freeze({ EMPTY: 'empty', PROBE: 'probe', TRANSFER: 'transfer', JOB: 'job' });
  const CARD_STATE = Object.freeze({
    PENDING: 'pending',
    QUEUED: 'queued',
    STARTING: 'starting',
    RUNNING: 'running',
    TERMINATING: 'terminating',
    COMPLETED: 'completed',
    FAILED: 'failed',
    DENIED: 'denied',
    EXPIRED: 'expired',
    CANCELLED: 'cancelled',
    UNKNOWN: 'unknown',
    READY: 'ready',
  });
  const CARD_KIND = Object.freeze({
    COMMAND: 'command',
    SOURCE: 'source',
    UPLOAD: 'upload',
    DOWNLOAD: 'download',
  });
  const OUTPUT_FORMAT = Object.freeze({ TEXT: 'text', JSON: 'json' });
  const DECISION_ACTION = Object.freeze({ APPROVE: 'approve', DENY: 'deny' });
  const BANNER_TONE = Object.freeze({ NONE: '', OK: 'ok', ERROR: 'error' });
  const THEME_VALUE = Object.freeze({ LIGHT: 'light', DARK: 'dark' });

  const ACTIVE_STATES = new Set([
    CARD_STATE.PENDING,
    CARD_STATE.QUEUED,
    CARD_STATE.STARTING,
    CARD_STATE.RUNNING,
    CARD_STATE.TERMINATING,
  ]);
  const STATE_LABEL_KEYS = Object.freeze({
    [CARD_STATE.PENDING]: 'statePending',
    [CARD_STATE.QUEUED]: 'stateQueued',
    [CARD_STATE.STARTING]: 'stateStarting',
    [CARD_STATE.RUNNING]: 'stateRunning',
    [CARD_STATE.TERMINATING]: 'stateTerminating',
    [CARD_STATE.COMPLETED]: 'stateCompleted',
    [CARD_STATE.FAILED]: 'stateFailed',
    [CARD_STATE.DENIED]: 'stateDenied',
    [CARD_STATE.EXPIRED]: 'stateExpired',
    [CARD_STATE.CANCELLED]: 'stateCancelled',
    [CARD_STATE.UNKNOWN]: 'stateUnknown',
  });
  const KIND_LABEL_KEYS = Object.freeze({
    [CARD_KIND.COMMAND]: 'kindCommand',
    [CARD_KIND.SOURCE]: 'kindSource',
    [CARD_KIND.UPLOAD]: 'kindUpload',
    [CARD_KIND.DOWNLOAD]: 'kindDownload',
  });

  /**
   * @type {{
   *   lang: string,
   *   mode: string,
   *   job: any,
   *   transfer: any,
   *   probe: any,
   *   meta: {
   *     ticket?: string,
   *     decisionTicket?: string,
   *     approvalTicket?: string,
   *     outputTicket?: string,
   *     viewTicket?: string,
   *     downloadTicket?: string,
   *     bootstrapTicket?: string,
   *     uiEnabled?: boolean,
   *     maxBytes?: number | null,
   *     [key: string]: any,
   *   },
   *   busy: boolean,
   *   outputFormat: string,
   *   outputText: string,
   *   outputEof: boolean,
   *   outputNextOffset: number,
   *   uploadActive: boolean,
   *   uploadPct: number,
   *   contextSeq: number,
   *   pollSeq: number,
   *   pollTimer: any,
   *   pollJobId: any,
   *   pollInFlight: boolean,
   * }}
   */
  const state = {
    lang: (nav.language || '').toLowerCase().startsWith(CARD_LOCALE.KO) ? CARD_LOCALE.KO : CARD_LOCALE.EN,
    mode: CARD_MODE.EMPTY,
    job: null,
    transfer: null,
    probe: null,
    meta: {},
    busy: false,
    outputFormat: OUTPUT_FORMAT.TEXT,
    outputText: '',
    outputEof: true,
    outputNextOffset: 0,
    uploadActive: false,
    uploadPct: 0,
    contextSeq: 0,
    pollSeq: 0,
    pollTimer: null,
    pollJobId: null,
    pollInFlight: false,
  };
  let liveUploadProgressEl = null;
  let liveUploadFillEl = null;
  let liveFileInputEl = null;
  let liveFileInputTransferKey = null;

  const $ = id => doc.getElementById(id);
  const langToggleEl = $('lang-toggle');
  const t = (key, vars = {}) => {
    const safeKey = String(key);
    const langDict = Object.hasOwn(DICT, state.lang) ? DICT[state.lang] : DICT[CARD_LOCALE.EN];
    let tmpl = safeKey;
    if (Object.hasOwn(langDict, safeKey)) {
      tmpl = langDict[safeKey];
    } else if (Object.hasOwn(DICT[CARD_LOCALE.EN], safeKey)) {
      tmpl = DICT[CARD_LOCALE.EN][safeKey];
    }
    return tmpl.replace(/\{([A-Za-z0-9_]+)}/g, (m, k) => (Object.hasOwn(vars, k) ? String(vars[k]) : m));
  };
  const utf8ByteLength = text => {
    if (!text) return 0;
    if (typeof TextEncoderRef === 'function') {
      return new TextEncoderRef().encode(text).length;
    }
    return text.length;
  };
  const isSafeHttpUrl = raw => {
    if (typeof raw !== 'string' || !raw.trim()) return false;
    if (typeof URLRef === 'function') {
      try {
        const parsed = new URLRef(raw);
        return parsed.protocol === 'http:' || parsed.protocol === 'https:';
      } catch {
        return false;
      }
    }
    return /^https?:\/\/\S+$/i.test(raw);
  };
  const el = (tag, attrs = {}, ...children) => {
    const node = doc.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (v === null || v === undefined) continue;
      if (k === 'className') node.className = v;
      else if (k === 'textContent') node.textContent = v;
      else if (k === 'disabled') {
        node.disabled = Boolean(v);
        if (v) node.setAttribute('disabled', 'disabled');
        else node.removeAttribute('disabled');
      }
      else if (k.startsWith('on') && typeof v === 'function') node.addEventListener(k.slice(2).toLowerCase(), v);
      else node.setAttribute(k, String(v));
    }
    for (const c of children) {
      if (c !== null && c !== undefined) node.append(c);
    }
    return node;
  };

  function showMessage(kind, text) {
    const msg = $('message');
    if (!text) {
      msg.hidden = true;
      msg.textContent = '';
      msg.className = 'banner';
      return;
    }
    msg.hidden = false;
    msg.textContent = text;
    msg.className = 'banner ' + (kind || BANNER_TONE.NONE);
  }

  function applyHostContext(ctx) {
    if (!ctx || typeof ctx !== 'object') return;
    if (ctx.theme === THEME_VALUE.DARK || ctx.theme === THEME_VALUE.LIGHT) {
      doc.documentElement.setAttribute('data-theme', ctx.theme);
    }
    if (typeof ctx.locale === 'string' && ctx.locale.trim().length > 0) {
      state.lang = ctx.locale.trim().toLowerCase().startsWith(CARD_LOCALE.KO) ? CARD_LOCALE.KO : CARD_LOCALE.EN;
    }
  }

  // Minimal MCP Apps postMessage JSON-RPC 2.0 host bridge.
  // Sandboxed MCP Apps iframes run in an opaque ("null") origin without a pre-shared host origin;
  // initial requests therefore use targetOrigin '*' gated by win.parent, and once a non-opaque
  // parent origin is observed we pin subsequent postMessage traffic and checks to that origin.
  let rpcSeq = 1;
  let pinnedHostOrigin = null;
  const pendingRpc = new Map();

  function clearPendingRpc() {
    const entries = [...pendingRpc.values()];
    pendingRpc.clear();
    for (const entry of entries) {
      clearTimeoutRef(entry.timer);
      const err = new Error(t('errCall'));
      err.cancelled = true;
      entry.reject(err);
    }
  }

  function targetPostOrigin() {
    return pinnedHostOrigin || '*';
  }

  function rpcRequest(method, params) {
    if (win.parent === win) {
      return Promise.reject(new Error(t('errNoHost')));
    }
    const id = rpcSeq++;
    let entry;
    const promise = new Promise((resolve, reject) => {
      const timer = setTimeoutRef(() => {
        pendingRpc.delete(id);
        reject(new Error(t('errTimeout')));
      }, 30000);
      entry = { resolve, reject, timer, promise: null };
      pendingRpc.set(id, entry);
      win.parent.postMessage({ jsonrpc: '2.0', id, method, params }, targetPostOrigin());
    });
    if (entry && pendingRpc.get(id) === entry) {
      entry.promise = promise;
    }
    return promise;
  }
  function rpcNotify(method, params) {
    if (win.parent !== win) {
      win.parent.postMessage({ jsonrpc: '2.0', method, params }, targetPostOrigin());
    }
  }

  const onMessage = event => {
    if (win.parent === win || event.source !== win.parent) return;
    if (pinnedHostOrigin && event.origin !== pinnedHostOrigin) return;
    const msg = event.data;
    if (!msg || typeof msg !== 'object' || msg.jsonrpc !== '2.0') return;
    if (!pinnedHostOrigin && typeof event.origin === 'string' && event.origin.length > 0 && event.origin !== 'null') {
      pinnedHostOrigin = event.origin;
    }
    if (msg.id !== undefined && pendingRpc.has(msg.id)) {
      const entry = pendingRpc.get(msg.id);
      pendingRpc.delete(msg.id);
      clearTimeoutRef(entry.timer);
      if (msg.error) entry.reject(new Error(msg.error.message || t('errCall')));
      else entry.resolve(msg.result);
      return;
    }
    if (msg.method === 'ui/notifications/tool-result' && msg.params) {
      applyToolResult(msg.params);
    } else if (msg.method === 'ui/notifications/host-context-changed' && msg.params) {
      hostContextSeq += 1;
      applyHostContext(msg.params);
      render();
    }
  };
  win.addEventListener('message', onMessage);

  function stopPoll() {
    state.pollSeq += 1;
    if (state.pollTimer) {
      clearIntervalRef(state.pollTimer);
      state.pollTimer = null;
    }
    state.pollJobId = null;
    state.pollInFlight = false;
  }

  function handlePageHide() {
    state.contextSeq += 1;
    stopPoll();
    clearPendingRpc();
    updateUploadProgress(false, 0);
    if (state.busy) {
      state.busy = false;
      render();
    }
  }
  function handlePageShow(ev) {
    if (ev?.persisted && state.mode === CARD_MODE.JOB && ACTIVE_STATES.has(state.job?.state)) {
      ensurePoll(state.job.id, true);
    }
  }
  let disposed = false;
  let hostContextSeq = 0;
  function dispose() {
    disposed = true;
    if (typeof win.removeEventListener === 'function') {
      win.removeEventListener('message', onMessage);
      win.removeEventListener('pagehide', handlePageHide);
      win.removeEventListener('pageshow', handlePageShow);
    }
    handlePageHide();
  }
  if (typeof win.addEventListener === 'function') {
    win.addEventListener('pagehide', handlePageHide);
    win.addEventListener('pageshow', handlePageShow);
  }

  async function callTool(name, args) {
    const res = await rpcRequest('tools/call', { name, arguments: args });
    if (res?.isError) {
      throw new Error(t('errCall'));
    }
    return res;
  }

  function extractToolErrorText(res) {
    if (Array.isArray(res?.content)) {
      for (const item of res.content) {
        if (item && item.type === 'text' && typeof item.text === 'string') {
          const trimmed = item.text.trim();
          if (trimmed.length > 0) return trimmed;
        }
      }
    }
    return t('errCall');
  }

  function transferKeyOf(tr) {
    return JSON.stringify([tr.direction || '', tr.target || 'default', tr.remotePath || '', Boolean(tr.elevate), Boolean(tr.overwrite)]);
  }

  /**
   * @param {{
   *   isError?: boolean,
   *   structuredContent?: any,
   *   content?: any[],
   *   _meta?: { sshApproval?: any, [key: string]: any },
   * }} res
   */
  function applyToolResult(res) {
    if (!res || typeof res !== 'object') return;
    if (res.isError === true) {
      showMessage(BANNER_TONE.ERROR, extractToolErrorText(res));
      return;
    }
    const sc = (res.structuredContent && typeof res.structuredContent === 'object' && !Array.isArray(res.structuredContent))
      ? res.structuredContent
      : null;
    if (!sc) return;

    const hasProbe = Object.hasOwn(sc, 'probe') && typeof sc.probe === 'string' && sc.probe.length > 0;
    const hasTransfer = Object.hasOwn(sc, 'transfer')
      && sc.transfer !== null
      && typeof sc.transfer === 'object'
      && !Array.isArray(sc.transfer);
    const hasJob = Object.hasOwn(sc, 'id') && typeof sc.id === 'string' && sc.id.length > 0
      && Object.hasOwn(sc, 'state') && typeof sc.state === 'string' && sc.state.length > 0;

    let nextMode = null;
    if (hasProbe) nextMode = CARD_MODE.PROBE;
    else if (hasTransfer) nextMode = CARD_MODE.TRANSFER;
    else if (hasJob) nextMode = CARD_MODE.JOB;
    else return;

    const meta = (res._meta && typeof res._meta.sshApproval === 'object' && res._meta.sshApproval !== null)
      ? res._meta.sshApproval
      : {};

    const isModeSwitch = nextMode !== state.mode;
    const isJobSwitch = nextMode === CARD_MODE.JOB && (state.mode !== CARD_MODE.JOB || state.job?.id !== sc.id);
    const isTransferSwitch = nextMode === CARD_MODE.TRANSFER && (
      state.mode !== CARD_MODE.TRANSFER
      || !state.transfer?.transfer
      || !sc.transfer
      || transferKeyOf(state.transfer.transfer) !== transferKeyOf(sc.transfer)
    );
    const isContextSwitch = isModeSwitch || isJobSwitch || isTransferSwitch;
    const preservedDisplay = {};
    if (state.meta.bridgeDisplayName !== undefined) preservedDisplay.bridgeDisplayName = state.meta.bridgeDisplayName;
    if (state.meta.targetDisplayName !== undefined) preservedDisplay.targetDisplayName = state.meta.targetDisplayName;

    if (isContextSwitch) {
      const hadSelectedFile = Boolean(liveFileInputEl?.files?.length);
      const wasTransferMode = state.mode === CARD_MODE.TRANSFER;
      state.contextSeq += 1;
      state.meta = { ...preservedDisplay, ...meta };
      state.outputText = '';
      state.outputEof = true;
      state.outputNextOffset = 0;
      state.uploadActive = false;
      state.uploadPct = 0;
      state.busy = false;
      liveFileInputEl = null;
      liveFileInputTransferKey = null;
      if (isTransferSwitch && wasTransferMode && hadSelectedFile) {
        showMessage(BANNER_TONE.NONE, t('fileSelectionReset'));
      } else {
        showMessage(BANNER_TONE.NONE, '');
      }
    } else if (nextMode === CARD_MODE.TRANSFER || (res._meta && Object.hasOwn(res._meta, 'sshApproval'))) {
      state.meta = { ...preservedDisplay, ...meta };
    } else {
      state.meta = { ...state.meta, ...meta };
    }

    if (nextMode === CARD_MODE.PROBE) {
      state.mode = CARD_MODE.PROBE;
      state.probe = sc;
      state.transfer = null;
      state.job = null;
      stopPoll();
    } else if (nextMode === CARD_MODE.TRANSFER) {
      state.mode = CARD_MODE.TRANSFER;
      state.transfer = sc;
      state.probe = null;
      state.job = null;
      stopPoll();
    } else if (nextMode === CARD_MODE.JOB) {
      state.mode = CARD_MODE.JOB;
      state.job = sc;
      state.probe = null;
      state.transfer = null;
      if (!ACTIVE_STATES.has(sc.state)) stopPoll();
      else ensurePoll(sc.id, isContextSwitch);
    }
    render();
  }

  function ensurePoll(jobId, forceRestart = false) {
    if (!jobId) {
      stopPoll();
      return;
    }
    if (!forceRestart && state.pollTimer && state.pollJobId === jobId) return;
    stopPoll();
    const myPollSeq = state.pollSeq;
    const myContextSeq = state.contextSeq;
    state.pollJobId = jobId;
    state.pollTimer = setIntervalRef(async () => {
      if (doc.hidden || state.busy || state.pollInFlight || myPollSeq !== state.pollSeq || myContextSeq !== state.contextSeq || state.pollJobId !== jobId) return;
      state.pollInFlight = true;
      try {
        const latest = await callTool('show-approval', { id: jobId });
        if (myPollSeq === state.pollSeq && myContextSeq === state.contextSeq && state.pollJobId === jobId) {
          if (latest?.isError) {
            stopPoll();
          }
          applyToolResult(latest);
        }
      } catch (err) {
        if (err?.cancelled || myPollSeq !== state.pollSeq || myContextSeq !== state.contextSeq) {
          return;
        }
        stopPoll();
        if (typeof consoleRef !== 'undefined' && typeof consoleRef.warn === 'function') {
          consoleRef.warn('MCP card status poll failed:', err);
        }
        showMessage(BANNER_TONE.ERROR, err?.message || t('errPoll'));
      } finally {
        if (myPollSeq === state.pollSeq) {
          state.pollInFlight = false;
        }
      }
    }, 2000);
  }

  function formatStateLabel(s) {
    const key = (typeof s === 'string' && Object.hasOwn(STATE_LABEL_KEYS, s))
      ? STATE_LABEL_KEYS[s]
      : 'stateUnknown';
    return t(key);
  }

  function formatKindLabel(k) {
    if (typeof k === 'string' && Object.hasOwn(KIND_LABEL_KEYS, k)) {
      return t(KIND_LABEL_KEYS[k]);
    }
    return k == null ? '—' : String(k);
  }

  function row(label, value, isMono = false) {
    return [
      el('dt', { textContent: label }),
      el('dd', { className: isMono ? 'mono' : '', textContent: value ?? '—' }),
    ];
  }

  async function withBusy(fn) {
    if (state.busy) return;
    const myContextSeq = state.contextSeq;
    state.busy = true;
    showMessage(BANNER_TONE.NONE, '');
    render();
    try {
      await fn(myContextSeq);
    } catch (err) {
      if (myContextSeq === state.contextSeq && !err?.cancelled) {
        showMessage(BANNER_TONE.ERROR, err?.message || t('errCall'));
      }
    } finally {
      if (myContextSeq === state.contextSeq) {
        state.busy = false;
        render();
      }
    }
  }

  function updateUploadProgress(active, pct) {
    state.uploadActive = active;
    state.uploadPct = pct;
    if (liveUploadProgressEl) {
      liveUploadProgressEl.hidden = !active;
      if (active) liveUploadProgressEl.removeAttribute('hidden');
      else liveUploadProgressEl.setAttribute('hidden', 'hidden');
    }
    if (liveUploadFillEl) {
      liveUploadFillEl.style.width = pct + '%';
    }
  }

  function renderOutputPanel() {
    const panel = $('output-panel');
    if (state.mode !== CARD_MODE.JOB) {
      panel.hidden = true;
      panel.replaceChildren();
      return;
    }
    const outRef = state.job?.result?.structuredContent?.output;
    const outputId = outRef?.id;
    if (!outputId && !state.outputText) {
      panel.hidden = true;
      panel.replaceChildren();
      return;
    }
    panel.hidden = false;
    const formatSelect = el('select', {
      'aria-label': t('outputFormatLabel'),
      disabled: state.busy ? 'disabled' : null,
    },
      el('option', { value: OUTPUT_FORMAT.TEXT, textContent: t('formatText') }),
      el('option', { value: OUTPUT_FORMAT.JSON, textContent: t('formatJson') })
    );
    formatSelect.disabled = state.busy;
    formatSelect.value = state.outputFormat;
    formatSelect.addEventListener('change', () => {
      if (state.busy) {
        formatSelect.value = state.outputFormat;
        return;
      }
      void readOutputPage(outputId, 0, formatSelect.value);
    });
    panel.replaceChildren(
      el('div', { className: 'controls' },
        el('span', { className: 'section-label', textContent: t('sectionOutput', { bytes: utf8ByteLength(state.outputText) }) }),
        formatSelect,
        !state.outputEof ? el('button', {
          type: 'button',
          className: 'small',
          textContent: t('nextPage'),
          disabled: state.busy ? 'disabled' : null,
          onClick: () => void readOutputPage(outputId, state.outputNextOffset),
        }) : null
      ),
      state.outputText ? el('pre', { textContent: state.outputText }) : null
    );
  }

  async function readOutputPage(outputId, offsetBytes, requestedFormat = state.outputFormat) {
    const targetJobId = state.job?.id;
    if (!targetJobId) return;
    await withBusy(async myContextSeq => {
      if (offsetBytes === 0 && requestedFormat === state.outputFormat) {
        state.outputText = '';
      }
      const ticket = state.meta.outputTicket || state.meta.viewTicket || state.meta.ticket;
      const res = await callTool('ui-read-command-output', {
        id: targetJobId,
        outputId,
        ticket,
        offsetBytes,
        format: requestedFormat,
      });
      if (myContextSeq !== state.contextSeq || state.mode !== CARD_MODE.JOB || state.job?.id !== targetJobId) {
        return;
      }
      if (res?.isError) {
        return;
      }
      const chunk = res?._meta?.sshOutput?.text ?? '';
      state.outputFormat = requestedFormat;
      state.outputText = offsetBytes === 0 ? chunk : state.outputText + chunk;
      state.outputEof = Boolean(res?.structuredContent?.eof ?? true);
      state.outputNextOffset = Number(res?.structuredContent?.nextOffset ?? 0);
      renderOutputPanel();
    });
  }

  function render() {
    doc.documentElement.lang = state.lang;
    $('footer-note').textContent = t('footerNote');
    const langToggle = langToggleEl;
    langToggle.textContent = state.lang === CARD_LOCALE.KO ? 'EN / 한국어' : 'KO / English';
    langToggle.setAttribute('aria-label', t('languageLabel'));
    $('eyebrow').textContent = state.meta.bridgeDisplayName || 'Opermand';
    $('meta-origin').textContent = state.meta.targetDisplayName || '';

    const titleEl = $('title');
    const introEl = $('intro');
    const statusEl = $('status');
    const detailsEl = $('details');
    const controlsEl = $('controls');
    liveUploadProgressEl = null;
    liveUploadFillEl = null;

    if (state.mode === CARD_MODE.EMPTY) {
      liveFileInputEl = null;
      liveFileInputTransferKey = null;
      titleEl.textContent = t('titleApproval');
      introEl.textContent = t('introApproval');
      statusEl.textContent = t('connecting');
      statusEl.removeAttribute('data-state');
      detailsEl.replaceChildren();
      controlsEl.replaceChildren();
      renderOutputPanel();
      return;
    }

    if (state.mode === CARD_MODE.PROBE) {
      liveFileInputEl = null;
      liveFileInputTransferKey = null;
      const probe = (state.probe && typeof state.probe === 'object') ? state.probe : null;
      if (!probe) {
        detailsEl.replaceChildren();
        controlsEl.replaceChildren();
        renderOutputPanel();
        return;
      }
      titleEl.textContent = t('titleProbe');
      introEl.textContent = t('introProbe');
      statusEl.textContent = probe.uiEnabled ? t('ready') : t('uiDisabled');
      statusEl.setAttribute('data-state', probe.uiEnabled ? CARD_STATE.COMPLETED : CARD_STATE.EXPIRED);
      detailsEl.replaceChildren(el('dl', { className: 'meta-grid' },
        ...row(t('probePublic'), probe.probe, true),
        ...row(t('probePrivate'), state.meta.privateMarker || '—', true),
        ...row(t('probeWebUrl'), state.meta.webUrl || '—', true)
      ));
      controlsEl.replaceChildren();
      renderOutputPanel();
      return;
    }

    if (state.mode === CARD_MODE.TRANSFER) {
      const transferState = (state.transfer && typeof state.transfer === 'object') ? state.transfer : null;
      const tr = (transferState && typeof transferState.transfer === 'object' && transferState.transfer !== null && !Array.isArray(transferState.transfer))
        ? transferState.transfer
        : null;
      if (!tr) {
        liveFileInputEl = null;
        liveFileInputTransferKey = null;
        detailsEl.replaceChildren();
        controlsEl.replaceChildren();
        renderOutputPanel();
        return;
      }
      titleEl.textContent = t('titleTransfer');
      introEl.textContent = t('introTransfer');
      statusEl.textContent = transferState.uiEnabled ? t('ready') : t('uiDisabled');
      statusEl.setAttribute('data-state', transferState.uiEnabled ? CARD_STATE.READY : CARD_STATE.EXPIRED);
      detailsEl.replaceChildren(el('dl', { className: 'meta-grid' },
        ...row(t('fieldDirection'), formatKindLabel(tr.direction)),
        ...row(t('fieldTarget'), tr.target || 'default'),
        ...row(t('fieldPath'), tr.remotePath, true),
        ...row(t('fieldMaxBytes'), transferState.maxBytes == null ? '—' : String(transferState.maxBytes)),
        ...row(t('fieldElevate'), tr.elevate ? t('yes') : t('no')),
        ...row(t('fieldOverwrite'), tr.overwrite ? t('yes') : t('no'))
      ));

      if (tr.direction === CARD_KIND.UPLOAD && transferState.uiEnabled) {
        const key = transferKeyOf(tr);
        if (!liveFileInputEl || liveFileInputTransferKey !== key) {
          liveFileInputEl = el('input', { id: 'upload-file-input', type: 'file' });
          liveFileInputTransferKey = key;
        }
        const fileInput = liveFileInputEl;
        fileInput.disabled = state.busy;
        const fill = el('div', { className: 'progress-fill' });
        fill.style.width = state.uploadPct + '%';
        const progress = el('div', { className: 'progress-bar', hidden: state.uploadActive ? null : 'hidden' }, fill);
        progress.hidden = !state.uploadActive;
        liveUploadProgressEl = progress;
        liveUploadFillEl = fill;
        const uploadBtn = el('button', {
          type: 'button',
          className: 'primary',
          textContent: t('startUpload'),
          disabled: state.busy ? 'disabled' : null,
          onClick: () => void handleFileUpload(tr, fileInput.files?.[0]),
        });
        controlsEl.replaceChildren(
          el('div', { className: 'upload-box' },
            el('label', { for: 'upload-file-input', textContent: t('chooseFile') }),
            fileInput,
            progress
          ),
          uploadBtn
        );
      } else {
        liveFileInputEl = null;
        liveFileInputTransferKey = null;
        controlsEl.replaceChildren();
      }
      renderOutputPanel();
      return;
    }

    // mode === CARD_MODE.JOB
    liveFileInputEl = null;
    liveFileInputTransferKey = null;
    const job = (state.job && typeof state.job === 'object') ? state.job : null;
    if (!job) {
      detailsEl.replaceChildren();
      controlsEl.replaceChildren();
      renderOutputPanel();
      return;
    }
    /** @type {{ remotePath?: string, fileName?: string, size?: number | string, sha256?: string }} */
    const op = (job.operation && typeof job.operation === 'object') ? job.operation : {};
    const uiEnabled = state.meta.uiEnabled !== false;
    titleEl.textContent = t('titleApproval');
    introEl.textContent = t('introApproval');
    statusEl.textContent = formatStateLabel(job.state);
    statusEl.setAttribute('data-state', typeof job.state === 'string' ? job.state : CARD_STATE.UNKNOWN);

    const dlItems = [
      ...row(t('fieldId'), job.id, true),
      ...row(t('fieldKind'), formatKindLabel(job.kind)),
      ...row(t('fieldTarget'), job.target),
      ...row(t('fieldProfile'), job.profile),
    ];
    if (job.kind === CARD_KIND.UPLOAD || job.kind === CARD_KIND.DOWNLOAD) {
      dlItems.push(...row(t('fieldPath'), op.remotePath, true));
      if (op.fileName) dlItems.push(...row(t('fieldFile'), op.fileName));
      if (op.size !== undefined) dlItems.push(...row(t('fieldSize'), String(op.size)));
      if (op.sha256) dlItems.push(...row(t('fieldDigest'), op.sha256, true));
    }

    const nodes = [el('dl', { className: 'meta-grid' }, ...dlItems)];
    if (job.command) {
      nodes.push(el('p', { className: 'section-label', textContent: t('sectionCommand') }));
      nodes.push(el('pre', { textContent: job.command }));
    }
    detailsEl.replaceChildren(...nodes);

    const buttons = [];
    const decisionTicket = state.meta.decisionTicket || state.meta.approvalTicket || state.meta.ticket;
    if (uiEnabled && job.state === CARD_STATE.PENDING && decisionTicket) {
      buttons.push(el('button', {
        type: 'button',
        className: 'primary',
        textContent: t('approve'),
        disabled: state.busy ? 'disabled' : null,
        onClick: () => void withBusy(async myContextSeq => {
          const res = await callTool('ui-decide-request', { id: job.id, action: DECISION_ACTION.APPROVE, ticket: decisionTicket });
          if (myContextSeq !== state.contextSeq || state.mode !== CARD_MODE.JOB || state.job?.id !== job.id) {
            return;
          }
          applyToolResult(res);
        }),
      }));
      buttons.push(el('button', {
        type: 'button',
        className: 'danger',
        textContent: t('deny'),
        disabled: state.busy ? 'disabled' : null,
        onClick: () => void withBusy(async myContextSeq => {
          const res = await callTool('ui-decide-request', { id: job.id, action: DECISION_ACTION.DENY, ticket: decisionTicket });
          if (myContextSeq !== state.contextSeq || state.mode !== CARD_MODE.JOB || state.job?.id !== job.id) {
            return;
          }
          applyToolResult(res);
        }),
      }));
    }

    const outId = job.result?.structuredContent?.output?.id;
    const outputTicket = state.meta.outputTicket || state.meta.viewTicket || state.meta.ticket;
    if (uiEnabled && outId && outputTicket) {
      buttons.push(el('button', {
        type: 'button',
        textContent: t('readOutput'),
        disabled: state.busy ? 'disabled' : null,
        onClick: () => {
          void readOutputPage(outId, 0);
        },
      }));
    }

    const dlTicket = state.meta.downloadTicket || state.meta.viewTicket || state.meta.ticket;
    if (uiEnabled && job.kind === CARD_KIND.DOWNLOAD && job.state === CARD_STATE.COMPLETED && dlTicket) {
      buttons.push(el('button', {
        type: 'button',
        className: 'primary',
        textContent: t('downloadFile'),
        disabled: state.busy ? 'disabled' : null,
        onClick: () => void withBusy(async myContextSeq => {
          const linkRes = await callTool('ui-download-link', { id: job.id, ticket: dlTicket });
          if (myContextSeq !== state.contextSeq || state.mode !== CARD_MODE.JOB || state.job?.id !== job.id) {
            return;
          }
          const dlUrl = linkRes?._meta?.sshApproval?.downloadUrl;
          if (dlUrl) {
            if (!isSafeHttpUrl(dlUrl)) {
              throw new Error(t('errInvalidUrl'));
            }
            try {
              await rpcRequest('ui/open-link', { url: dlUrl });
              if (myContextSeq !== state.contextSeq) return;
              showMessage(BANNER_TONE.OK, `${t('openDownloadUrl')}: ${dlUrl}`);
            } catch (openErr) {
              if (myContextSeq !== state.contextSeq) return;
              if (typeof consoleRef !== 'undefined' && typeof consoleRef.warn === 'function') {
                consoleRef.warn('MCP host ui/open-link failed:', openErr);
              }
              showMessage(BANNER_TONE.ERROR, `${t('errOpenLink')}: ${dlUrl}`);
            }
          }
        }),
      }));
    }

    controlsEl.replaceChildren(...buttons);
    renderOutputPanel();
  }

  async function handleFileUpload(transfer, file) {
    if (!file) {
      showMessage(BANNER_TONE.ERROR, t('errNoFile'));
      return;
    }
    const maxBytes = state.transfer?.maxBytes;
    if (typeof maxBytes !== 'number' || !Number.isFinite(maxBytes) || maxBytes < 0) {
      showMessage(BANNER_TONE.ERROR, t('errCall'));
      return;
    }
    if (file.size > maxBytes) {
      showMessage(BANNER_TONE.ERROR, t('errFileTooLarge', { max: maxBytes }));
      return;
    }
    if (!cryptoRef?.subtle?.digest) {
      showMessage(BANNER_TONE.ERROR, t('errNoCrypto'));
      return;
    }
    await withBusy(async myContextSeq => {
      try {
        updateUploadProgress(true, 0);
        showMessage(BANNER_TONE.NONE, t('hashing'));
        const buf = await file.arrayBuffer();
        if (myContextSeq !== state.contextSeq) return;
        const digest = new Uint8ArrayRef(await cryptoRef.subtle.digest('SHA-256', buf));
        if (myContextSeq !== state.contextSeq) return;
        const sha256 = Array.from(digest, b => b.toString(16).padStart(2, '0')).join('');

        const fresh = await callTool('show-file-transfer', transfer);
        if (myContextSeq !== state.contextSeq) return;
        const bootTicket = fresh?._meta?.sshApproval?.bootstrapTicket || state.meta.bootstrapTicket;
        const begun = await callTool('ui-upload-begin', {
          transfer,
          ticket: bootTicket,
          fileName: file.name,
          size: file.size,
          sha256,
        });
        if (myContextSeq !== state.contextSeq) return;
        const sc = (begun && typeof begun === 'object' && begun.structuredContent && typeof begun.structuredContent === 'object')
          ? begun.structuredContent
          : null;
        const begunMeta = (begun && typeof begun === 'object' && begun._meta && typeof begun._meta === 'object' && begun._meta.sshApproval && typeof begun._meta.sshApproval === 'object')
          ? begun._meta.sshApproval
          : null;
        const transferId = (sc && typeof sc.transferId === 'string' && sc.transferId.length > 0) ? sc.transferId : null;
        const uploadTicket = (begunMeta && typeof begunMeta.uploadTicket === 'string' && begunMeta.uploadTicket.length > 0) ? begunMeta.uploadTicket : null;
        if (!transferId || !uploadTicket) {
          throw new Error(t('errUploadBeginInvalid'));
        }
        const chunkBytes = 256 * 1024;
        const totalChunks = file.size === 0 ? 0 : Math.ceil(file.size / chunkBytes);

        if (totalChunks === 0) {
          updateUploadProgress(true, 100);
          showMessage(BANNER_TONE.NONE, t('uploading', { pct: 100 }));
        } else {
          for (let seq = 0; seq < totalChunks; seq++) {
            if (myContextSeq !== state.contextSeq) return;
            const start = seq * chunkBytes;
            const len = Math.min(chunkBytes, file.size - start);
            const view = new Uint8ArrayRef(buf, start, len);
            const parts = [];
            for (let i = 0; i < view.length; i += 8192) {
              parts.push(String.fromCharCode.apply(null, view.subarray(i, i + 8192)));
            }
            await callTool('ui-upload-chunk', {
              id: transferId,
              ticket: uploadTicket,
              sequence: seq,
              data: btoaRef(parts.join('')),
            });
            if (myContextSeq !== state.contextSeq) return;
            const pct = Math.round(((seq + 1) / totalChunks) * 100);
            updateUploadProgress(true, pct);
            showMessage(BANNER_TONE.NONE, t('uploading', { pct }));
          }
        }

        const finished = await callTool('ui-upload-finish', { id: transferId, ticket: uploadTicket });
        if (myContextSeq !== state.contextSeq) return;
        applyToolResult(finished);
        showMessage(BANNER_TONE.OK, t('uploadDone'));
      } finally {
        if (myContextSeq === state.contextSeq) {
          updateUploadProgress(false, 0);
        }
      }
    });
  }

  langToggleEl.addEventListener('click', () => {
    state.lang = state.lang === CARD_LOCALE.KO ? CARD_LOCALE.EN : CARD_LOCALE.KO;
    render();
  });

  render();
  if (win.parent !== win) {
    const initContextSeq = state.contextSeq;
    const initHostContextSeq = hostContextSeq;
    rpcRequest('ui/initialize', {
      appInfo: { name: 'Opermand Card', version: '4.5.4' },
      appCapabilities: {},
      protocolVersion: '2026-01-26',
    }).then(init => {
      if (disposed || initContextSeq !== state.contextSeq || initHostContextSeq !== hostContextSeq) return;
      applyHostContext(init?.hostContext);
      rpcNotify('ui/notifications/initialized', {});
      render();
    }).catch(err => {
      if (err?.cancelled) return;
      if (typeof consoleRef !== 'undefined' && typeof consoleRef.warn === 'function') {
        consoleRef.warn('MCP host ui/initialize failed:', err);
      }
    });
  }

  return {
    dispose,
    getPendingRpcPromises: () => [...pendingRpc.values()].map(entry => entry.promise).filter(Boolean),
  };
}
