(function() {
  if (window.__chronoInterceptInstalled) return;
  window.__chronoInterceptInstalled = true;

  let lastAuthSignature = '';
  let cachedTokens = null;

  const parseHeaders = (headers) => {
    const extracted = {};
    if (headers instanceof Headers) {
      headers.forEach((value, key) => {
        extracted[key.toLowerCase()] = value;
      });
    } else if (typeof headers === 'object' && headers !== null) {
      for (const key in headers) {
        extracted[key.toLowerCase()] = headers[key];
      }
    }
    return extracted;
  };

  const decryptShipsyAES = async (encryptedHex) => {
    if (!encryptedHex || typeof encryptedHex !== 'string' || encryptedHex.length <= 16) return encryptedHex;
    try {
      const keyStr = "8b7e156228aed2a6abf7152985cf4f9c";
      const t = encryptedHex.substring(0, 16);
      const a = encryptedHex.substring(16);
      const iv = new TextEncoder().encode(t);
      const match = a.match(/.{1,2}/g);
      if (!match) return encryptedHex;
      const ciphertextBytes = new Uint8Array(match.map(byte => parseInt(byte, 16)));

      const cryptoKey = await window.crypto.subtle.importKey(
        "raw",
        new TextEncoder().encode(keyStr),
        "AES-CBC",
        false,
        ["decrypt"]
      );

      const decryptedBuffer = await window.crypto.subtle.decrypt(
        { name: "AES-CBC", iv: iv },
        cryptoKey,
        ciphertextBytes
      );

      return new TextDecoder().decode(decryptedBuffer);
    } catch (_) {
      return encryptedHex;
    }
  };

  const notifyExtension = async (extracted) => {
    let rawAccess = extracted['access-token'] || '';
    let rawUid = extracted['user-id'] || '';
    if (!rawAccess) return;

    const orgId = extracted['organisation-id'] || 'chronodiali';
    const appType = extracted['application-type'] || 'ops';
    const sig = `${rawAccess}|${rawUid}|${orgId}|${appType}`;
    if (sig === lastAuthSignature && cachedTokens) return;
    lastAuthSignature = sig;

    let accessToken = rawAccess;
    let userId = rawUid;
    if (accessToken.length > 50 && /^[a-f0-9]+$/i.test(accessToken)) {
      accessToken = await decryptShipsyAES(accessToken) || accessToken;
    }
    if (userId && userId.length > 30 && /^[a-f0-9]+$/i.test(userId)) {
      userId = await decryptShipsyAES(userId) || userId;
    }

    cachedTokens = {
      'access-token': accessToken,
      'user-id': userId,
      'organisation-id': orgId,
      'application-type': appType
    };
    window.postMessage({
      type: 'CHRONO_TOKENS',
      tokens: cachedTokens
    }, '*');
  };

  // Automatically read & decrypt from Shipsy localStorage if present
  const checkLocalStorageAuth = async () => {
    try {
      const encUid = localStorage.getItem('___USER_ID__');
      const encToken = localStorage.getItem('__AUTH_TOKEN__');
      const orgId = localStorage.getItem('__ORGANISATION_ID__') || 'chronodiali';
      if (encUid || encToken) {
        const userId = encUid ? await decryptShipsyAES(encUid) : '';
        const accessToken = encToken ? await decryptShipsyAES(encToken) : '';
        if (accessToken) {
          notifyExtension({
            'access-token': accessToken,
            'user-id': userId || '2540768522926034221',
            'organisation-id': orgId,
            'application-type': 'ops'
          });
        }
      }
    } catch (_) {}
  };
  checkLocalStorageAuth();

  const shouldCaptureResponse = (url) => {
    if (!url || typeof url !== 'string') return false;
    return url.includes('getReconciliationData') ||
      url.includes('transactionsHistory') ||
      url.includes('transaction') ||
      url.includes('Transaction');
  };

  const notifyApiIntercept = (url, method, body, responseText) => {
    window.postMessage({
      type: 'CHRONO_API_INTERCEPT',
      payload: { url, method, body, response: responseText }
    }, '*');
  };

  // Intercept Fetch API cleanly
  const originalFetch = window.fetch;
  if (typeof originalFetch === 'function') {
    window.fetch = async function(...args) {
      const url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url ? args[0].url : '');
      const options = args[1] || {};

      if (options.headers) {
        notifyExtension(parseHeaders(options.headers));
      }

      const response = await originalFetch.apply(this, args);

      if (shouldCaptureResponse(url)) {
        const clonedRes = response.clone();
        clonedRes.text().then(text => {
          const bodyStr = options.body ? (typeof options.body === 'string' ? options.body : JSON.stringify(options.body)) : '';
          notifyApiIntercept(url, options.method || 'GET', bodyStr, text);
        }).catch(() => {});
      }

      return response;
    };
  }

  // Intercept XMLHttpRequest via prototype without replacing constructor
  // (Preserves XMLHttpRequest.DONE, instanceof checks, upload events, etc.)
  const xhrProto = window.XMLHttpRequest && window.XMLHttpRequest.prototype;
  if (xhrProto && !xhrProto.__chronoPatched) {
    xhrProto.__chronoPatched = true;
    const origSetHeader = xhrProto.setRequestHeader;
    const origSend = xhrProto.send;

    xhrProto.setRequestHeader = function(header, value) {
      if (!this._chronoHeaders) this._chronoHeaders = {};
      const key = String(header || '').toLowerCase();
      if (key === 'access-token' || key === 'user-id' || key === 'organisation-id' || key === 'application-type') {
        this._chronoHeaders[key] = value;
      }
      return origSetHeader.apply(this, arguments);
    };

    xhrProto.send = function(body) {
      if (this._chronoHeaders && this._chronoHeaders['access-token']) {
        notifyExtension(this._chronoHeaders);
      }
      this.addEventListener('load', function() {
        if (shouldCaptureResponse(this.responseURL)) {
          try {
            const bodyStr = body ? (typeof body === 'string' ? body : JSON.stringify(body)) : '';
            notifyApiIntercept(this.responseURL, 'POST', bodyStr, this.responseText);
          } catch (_) {}
        }
      });
      return origSend.apply(this, arguments);
    };
  }
})();
