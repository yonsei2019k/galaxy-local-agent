function (request) {
  "use strict";

  const ownerDocument = document;
  const selector = 'a[href],button,input:not([type=hidden]),select,textarea,[role=button],[role=link],[role=tab],[role=menuitem],[role=checkbox],[role=option],[onclick],[contenteditable=true]';
  const maxElements = 120;
  const maxScanned = 4096;
  const maxText = 12000;
  const fail = error => ({error});
  const textOf = e => ((e.getAttribute('aria-labelledby') || '').trim().split(/\s+/).filter(Boolean).slice(0, 12)
      .map(id => ownerDocument.getElementById(id)?.textContent || '').join(' ').trim() || e.getAttribute('aria-label') ||
    (e.labels && e.labels.length ? Array.from(e.labels).map(l => l.innerText).join(' ') : '') ||
    e.innerText || (['button', 'submit', 'reset'].includes(e.type) && e.value) ||
    e.placeholder || e.title || e.alt ||
    e.querySelector('img[alt]')?.getAttribute('alt') ||
    e.querySelector('img[title]')?.getAttribute('title') ||
    e.querySelector('svg > title')?.textContent ||
    (e.matches('a,button,[role=button],[onclick]') && e.querySelector('img,svg') ? '이미지 버튼' : '')
  ).replace(/\s+/g, ' ').trim().slice(0, 120);
  const visible = e => {
    const r = e.getBoundingClientRect();
    const view = e.ownerDocument.defaultView;
    if (!view) return false;
    const s = view.getComputedStyle(e);
    return r.width > 1 && r.height > 1 && s.visibility !== 'hidden' && s.display !== 'none' &&
      r.bottom > 0 && r.top < view.innerHeight * 3 && r.right > 0 && r.left < view.innerWidth;
  };


  const containsPan = text => {
    for (const hit of text.matchAll(/(?:^|[^\d])[0-9](?:[ -]?[0-9]){12,18}(?![ -]?[0-9])/g)) {
      const digits = hit[0].replace(/\D/g, '');
      if (digits.length < 13 || digits.length > 19 || new Set(digits).size < 2) continue;
      let sum = 0;
      for (let i = digits.length - 1; i >= 0; i--) {
        let digit = Number(digits[i]);
        if ((digits.length - 1 - i) % 2) digit = digit * 2 > 9 ? digit * 2 - 9 : digit * 2;
        sum += digit;
      }
      if (sum % 10 === 0) return true;
    }
    return false;
  };

  const authKeys = new Set(['accesstoken','refreshtoken','idtoken','token','session','sessionid','code','authcode',
    'authorizationcode','state','nonce','oauth','oauthtoken','oauthverifier','redirecturi','redirecturl','returnurl',
    'callback','codechallenge','codeverifier','password','passwd','otp','authorization','credential','apikey',
    'signature','sig','samlrequest','samlresponse','relaystate']);
  const carriesAuthContext = raw => {
    if (!raw || !/[?#]/.test(raw)) return false;
    try {
      const uri = new URL(raw);
      const keys = [...uri.searchParams.keys()];
      for (const part of uri.hash.slice(1).split(/[?&]/))
        keys.push(decodeURIComponent(part.split('=',1)[0]));
      return keys.some(key => authKeys.has(key.toLowerCase().replace(/[^a-z0-9]/g,'')));
    } catch (_) { return true; }
  };
  const protectedKind = (root = ownerDocument) => {
    const controls = root.querySelectorAll('input:not([type=hidden]),select,textarea');
    if (controls.length > maxScanned) return 'unreadable';
    let login = false;
    let challenge = false;
    for (const field of controls) {
      if (!field.getClientRects().length) continue;
      const labelIds = (field.getAttribute('aria-labelledby') || '').trim().split(/\s+/).filter(Boolean).slice(0, 12);
      const name = [field.name, field.id, field.placeholder, field.getAttribute('aria-label'),
        ...labelIds.map(id => root.getElementById(id)?.textContent),
        ...Array.from(field.labels || [], label => label.textContent || label.innerText)].join(' ');
      if (/(?:^|\s)cc-[a-z-]+(?:\s|$)/i.test(field.autocomplete || '') ||
          /card[\s_.-]*(?:number|no|num|expiry|expiration|cvc|cvv|pin)|(?:^|\W)(?:cvv|cvc|csc)(?:$|\W)|카드[\s_-]*(?:번호|비밀번호)|카드.+유효기간/i.test(name) ||
          containsPan(String(field.value || ''))) return 'payment';
      if (field.type === 'password' || /(?:^|\s)(?:current-password|new-password)(?:\s|$)/i.test(field.autocomplete || '')) login = true;
      if (/(?:^|\s)one-time-code(?:\s|$)/i.test(field.autocomplete || '') ||
          /\b(?:otp|mfa|2fa)[a-z0-9_-]*|(?:auth(?:entication)?|verification|one[ -]?time|security)[\s_.-]*code|인증[\s_.-]*(?:번호|코드)|보안[\s_.-]*코드|일회용[\s_.-]*(?:번호|코드)/i.test(name)) challenge = true;
    }
    const url = root === ownerDocument ? location.href : root.URL || '';
    const text = root.body?.innerText || (root.host ? root.textContent : '') || '';
    if (containsPan(url) || containsPan(text)) return 'payment';
    const markers = root.querySelectorAll('img[alt],img[aria-label],canvas[aria-label],svg[aria-label],iframe[title],[role=img][aria-label]');
    if (markers.length > maxScanned) return 'unreadable';
    for (const node of markers) {
      const label = [node.getAttribute('alt'),node.getAttribute('aria-label'),node.getAttribute('title')].join(' ').slice(0,256);
      if (node.getClientRects().length && getComputedStyle(node).visibility === 'visible' && !node.closest('[inert],[hidden],[aria-hidden=true]') &&
          /(?:QR|큐알).{0,24}(?:로그인|인증|sign[ -]?in|verification)|(?:로그인|인증|sign[ -]?in|verification).{0,24}(?:QR|큐알)|\b(?:reCAPTCHA|hCaptcha)\b|자동\s*입력\s*(?:방지|확인)/i.test(label)) challenge = true;
    }
    const notices = root.querySelectorAll('[role=status],[role=alert],dialog[open],[role=dialog]');
    if (notices.length > maxScanned) return 'unreadable';
    for (const node of notices) {
      if (node.getClientRects().length && getComputedStyle(node).visibility === 'visible' && !node.closest('[inert],[hidden],[aria-hidden=true]') &&
          /(?:휴대폰|기기)에서\s*(?:로그인\s*|인증\s*)?요청을\s*승인해\s*주세요|approve\s+(?:the\s+)?(?:sign[ -]?in|verification)\s+request\s+on\s+your\s+(?:phone|device)/i.test((node.innerText || '').slice(0,512))) challenge = true;
    }
    if (challenge) return 'challenge';
    return login ? 'login' : carriesAuthContext(url) ? 'callback' : null;
  };

  // Check that a human pointer would reach this control in the current viewport.
  const receivesClick = node => {
    if (node.closest('[inert],[aria-disabled=true]')) return false;
    const rect = node.getBoundingClientRect();
    const view = ownerDocument.defaultView;
    const left = Math.max(0, rect.left);
    const top = Math.max(0, rect.top);
    const right = Math.min(view.innerWidth, rect.right);
    const bottom = Math.min(view.innerHeight, rect.bottom);
    if (right - left <= 1 || bottom - top <= 1) return false;
    const hit = ownerDocument.elementFromPoint((left + right) / 2, (top + bottom) / 2);
    return hit !== null && node.contains(hit);
  };

  const describe = (node, ref) => {
    const tag = node.tagName.toLowerCase();
    const form = node.form || null;
    const options = tag === 'select' ? Array.from(node.options).slice(0, 30) : [];
    const item = {
      ref, tag, role: node.getAttribute('role') || '', type: (node.getAttribute('type') || '').toLowerCase(),
      label: textOf(node), name: node.name || '', id: node.id || '', placeholder: node.placeholder || '',
      autocomplete: node.autocomplete || '', disabled: !!node.disabled || node.matches(':disabled,[aria-disabled=true]'),
      editable: node.isContentEditable || ['input','textarea','select'].includes(tag),
    };
    if (tag === 'a' && !item.disabled && !item.editable && !node.hasAttribute('download') &&
        !node.hasAttribute('ping') && !node.hasAttribute('onclick') && !node.closest('form') &&
        (!node.target || node.target === '_self') && (!item.role || item.role === 'link')) {
      item.ruleHref = node.href;
    } else if (tag === 'a' && node.hasAttribute('download') && !item.disabled &&
        !node.closest('form') && !node.hasAttribute('onclick') && (!node.target || node.target === '_self')) {
      try {
        const url = new URL(node.href);
        if (url.protocol === 'blob:' && url.origin === location.origin)
          item.ruleHref = node.href;
      } catch (_) { /* No eligible link. */ }
    }
    if (item.ruleHref && carriesAuthContext(item.ruleHref)) delete item.ruleHref;
    if (form && node.type === 'submit' && ['INPUT','BUTTON'].includes(node.tagName) &&
        (node.getAttribute('formmethod') || form.method || '').toLowerCase() === 'post' &&
        (!node.getAttribute('formtarget') && (!form.target || form.target === '_self'))) {
      item.assessmentForm = (node.getAttribute('formaction') ? node.formAction : form.action).slice(0,2049);
      if (carriesAuthContext(item.assessmentForm)) delete item.assessmentForm;
    }
    const row = node.closest('tr,[role=row],li');
    const nearby = (row?.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 144);
    if (nearby) item.nearby = nearby;
    if (tag === 'select') item.options = options.map(o => o.text.trim().slice(0, 60));
    // The host receives only eligible link destinations and keeps them out of the model view.
    const binding = JSON.stringify([item, node.href, node.target, node.type, node.formAction, node.formMethod,
      node.formTarget, form && [form.action, form.method, form.target],
      options.map(o => [o.value, o.matches(':disabled')])]);
    return {node, form, options, item, binding};
  };

  const page = () => {
    const text = document.body ? document.body.innerText : '';
    return {
      url: location.href, title: document.title.slice(0, 200),
      text: text.replace(/\n{3,}/g, '\n\n').slice(0, maxText), truncated: text.length > maxText,
    };
  };

  const collect = () => {
    const content = [];
    const surrounding = [];
    const nodes = document.querySelectorAll(selector);
    let omitted = nodes.length > maxScanned;
    for (let i = 0; i < Math.min(nodes.length, maxScanned); i++) {
      const node = nodes[i];
      if (!visible(node)) continue;
      const main = node.closest('main,[role=main],article,tbody,[role=row]');
      const bucket = main ? content : surrounding;
      if (bucket.length < maxElements) bucket.push(node);
      else omitted = true;
    }
    const ordered = content.concat(surrounding);
    const controls = ordered.slice(0, maxElements).map((node, i) => describe(node, 'e' + (i + 1)));
    const scroll = document.scrollingElement;
    const viewport = ownerDocument.defaultView.innerHeight;
    const navigation = {
      canScrollUp: !!scroll && scroll.scrollTop > 2,
      canScrollDown: !!scroll && scroll.scrollHeight - scroll.scrollTop - viewport > 2,
      controlsIncomplete: omitted || ordered.length > maxElements,
      hasNestedContent: document.querySelectorAll('iframe,frame').length > 0 ||
        Array.prototype.slice.call(document.querySelectorAll('*'), 0, maxScanned).some(node => !!node.shadowRoot),
    };
    return {page: page(), controls, navigation};
  };

  const observationControl = ({node, item}) => {
    const rect = node.getBoundingClientRect();
    return {...item,
      ...(rect.top >= ownerDocument.defaultView.innerHeight ? {position: 'below_viewport'} : {})};
  };

  const sameControl = (a, b) => a.node === b.node && a.form === b.form && a.binding === b.binding &&
    a.options.length === b.options.length && a.options.every((node, i) => node === b.options[i]);

  const protectedTree = (requireAllFrames = false) => {
    const roots = [ownerDocument];
    let inspected = 0;
    let found = null;
    for (const root of roots) {
      const kind = protectedKind(root);
      if (kind === 'payment' || kind === 'unreadable') return kind;
      if (kind === 'challenge' || kind === 'login' && found !== 'challenge' || !found) found = kind;
      const elements = root.querySelectorAll('*');
      inspected += elements.length;
      if (inspected > 4 * maxScanned) return 'unreadable';
      for (const element of elements) {
        if (element.shadowRoot) roots.push(element.shadowRoot);
      }
      for (const frame of root.querySelectorAll('iframe,frame')) {
        const child = frame.contentDocument;
        if (!child?.defaultView || child.readyState !== 'complete') {
          if (requireAllFrames) return 'unreadable';
          continue;
        }
        roots.push(child);
      }
      if (roots.length > 32) return 'unreadable';
    }
    return found;
  };
  const safeForExport = () => protectedTree(true) === null;

  if (request.action === 'printSnapshot') {
    if (!ownerDocument.body || ownerDocument.readyState !== 'complete' || protectedTree() !== null)
      return fail('PAGE_SECURITY_CHECK_INCOMPLETE');

    // Build an independent text document. A closed component has no reachable text nodes
    // in this projection; the live WebView and its controls are never sent to the PDF writer.
    const block = /^(?:address|article|aside|blockquote|caption|dd|div|dl|dt|figcaption|figure|footer|h[1-6]|header|li|main|nav|ol|p|pre|section|table|tbody|tfoot|thead|tr|ul)$/;
    const inline = /^(?:a|abbr|b|bdi|bdo|br|cite|code|del|em|i|ins|kbd|mark|q|s|samp|small|span|strong|sub|sup|td|th|time|u|var|wbr)$/;
    const range = ownerDocument.createRange();
    const boundedOverflow = /^(?:auto|scroll|hidden|clip)$/;
    const fullDocument = {left:-Infinity, right:Infinity, top:-Infinity, bottom:Infinity};
    function clipToElement(clip,node,style) {
      const rootScroller = node === ownerDocument.body || node === ownerDocument.documentElement;
      const clips = value => rootScroller ? value === 'hidden' || value === 'clip' : boundedOverflow.test(value);
      const paintContained = /(?:^|\s)(?:paint|content|strict)(?:\s|$)/.test(style.contain) ||
        style.contentVisibility === 'auto';
      const x = paintContained || clips(style.overflowX);
      const y = paintContained || clips(style.overflowY);
      if (!x && !y) return clip;
      const rect = node.getBoundingClientRect();
      // Client boxes and text ranges share units only on unscaled clipping containers.
      if (style.transform !== 'none' || Math.abs(rect.width - node.offsetWidth) > 1 ||
          Math.abs(rect.height - node.offsetHeight) > 1) return null;
      const left = rect.left + node.clientLeft, top = rect.top + node.clientTop;
      return {
        left:x ? Math.max(clip.left,left) : clip.left, right:x ? Math.min(clip.right,left + node.clientWidth) : clip.right,
        top:y ? Math.max(clip.top,top) : clip.top, bottom:y ? Math.min(clip.bottom,top + node.clientHeight) : clip.bottom,
      };
    }
    let text = '';
    let count = 0;
    function append(node, depth, clip) {
      if (++count > 4 * maxScanned || depth > 64 || text.length > maxText) return false;
      if (node.nodeType === 3) {
        range.selectNodeContents(node);
        const fragments = Array.from(range.getClientRects()).filter(rect => rect.width > 0 && rect.height > 0);
        // Omit a partially clipped node rather than copying characters that were not visible.
        if (fragments.length && fragments.every(rect =>
            rect.left >= clip.left && rect.right <= clip.right && rect.top >= clip.top && rect.bottom <= clip.bottom))
          text += node.textContent.replace(/\s+/g,' ');
        return true;
      }
      const tag = node.localName;
      if (!tag || !block.test(tag) && !inline.test(tag) || node.shadowRoot || node.hasAttribute('is') ||
          node.hasAttribute('contenteditable') || node.closest('[hidden],[aria-hidden=true],[inert]') ||
          !node.getClientRects().length) return true;
      const style = ownerDocument.defaultView.getComputedStyle(node);
      if (style.visibility !== 'visible' || Number(style.opacity) === 0 ||
          /\bopacity\(\s*(?:0(?:\.0+)?%?)\s*\)/.test(style.filter) ||
          style.clipPath !== 'none' || style.clip !== 'auto' ||
          node.checkVisibility?.({opacityProperty:true,visibilityProperty:true,contentVisibilityAuto:true}) === false) return true;
      const childClip = clipToElement(clip,node,style);
      if (!childClip || childClip.left >= childClip.right || childClip.top >= childClip.bottom) return true;
      if (block.test(tag) || tag === 'br') text += '\n';
      for (const child of node.childNodes) if (!append(child, depth + 1, childClip)) return false;
      if (block.test(tag)) text += '\n';
      else if (tag === 'td' || tag === 'th') text += '  ';
      return true;
    }
    const view = ownerDocument.defaultView;
    const rootClip = clipToElement(fullDocument,ownerDocument.documentElement,view.getComputedStyle(ownerDocument.documentElement));
    const bodyClip = rootClip && clipToElement(rootClip,ownerDocument.body,view.getComputedStyle(ownerDocument.body));
    if (!bodyClip) return fail('PAGE_SECURITY_CHECK_INCOMPLETE');
    for (const child of ownerDocument.body.childNodes)
      if (!append(child, 1, bodyClip)) return fail('PAGE_SECURITY_CHECK_INCOMPLETE');
    text = text.replace(/[ \t]+\n/g,'\n').replace(/\n{3,}/g,'\n\n').trim();
    if (!text || text.length > maxText || containsPan(text)) return fail('PAGE_SECURITY_CHECK_INCOMPLETE');
    return {text};
  }
  if (request.action === 'securityCheck') return {safe: safeForExport()};
  if (request.action === 'ownerAuthGate') {
    if (ownerDocument.readyState !== 'complete' || !ownerDocument.body) return {gate: 'unreadable'};
    return {gate: protectedTree() || 'clear'};
  }
  if (!Object.prototype.hasOwnProperty.call(ownerDocument, request.key)) {
    if (request.action !== 'observe') return fail('SNAPSHOT_STALE');
    let observed;
    let blobPdf;
    const mediaPlayers = new WeakMap();
    let nextMediaId = 0;
    const mediaEvidence = (pauseSignature = null) => {
      const candidates = [];
      const documents = [{doc: ownerDocument, depth: 0}];
      let frames = 0;
      let inaccessible = false;
      for (const {doc, depth} of documents) {
        const media = doc.querySelectorAll('video,audio');
        if (media.length > 32) return {status: 'media_scan_limit'};
        for (const node of media) {
          if (node instanceof doc.defaultView.HTMLMediaElement && node.isConnected &&
              (node.tagName.toLowerCase() === 'audio' || visible(node)) && node.currentSrc) {
            candidates.push(node);
            if (candidates.length > 1) return {status: 'multiple_players'};
          }
        }
        for (const frame of doc.querySelectorAll('iframe,frame')) {
          if (++frames > 12) return {status: 'media_scan_limit'};
          if (!frame.isConnected || !visible(frame)) continue;
          if (depth >= 3) return {status: 'media_scan_limit'};
          const child = frame.contentDocument;
          if (child?.defaultView) documents.push({doc: child, depth: depth + 1});
          else inaccessible = true;
        }
      }
      if (!candidates.length) return {status: inaccessible ? 'frame_unavailable' : 'player_unavailable'};
      const player = candidates[0];
      let identity = mediaPlayers.get(player);
      if (!identity) {
        identity = {id: request.snapshotId + ':' + ++nextMediaId, epoch: 0, source: player.currentSrc};
        for (const event of ['seeking', 'emptied', 'loadstart'])
          player.addEventListener(event, () => { identity.epoch++; });
        mediaPlayers.set(player, identity);
      }
      if (identity.source !== player.currentSrc) {
        identity.epoch++;
        identity.source = player.currentSrc;
      }
      if (pauseSignature === identity.id + ':' + identity.epoch) player.pause();
      const millis = value => Number.isFinite(value) && value >= 0 && value <= 86400 ? Math.round(value * 1000) : null;
      return {status: 'observed', playerId: identity.id, epoch: identity.epoch,
        positionMs: millis(player.currentTime), durationMs: millis(player.duration),
        paused: player.paused, ended: player.ended, seeking: player.seeking, readyState: player.readyState,
        rate: Number.isFinite(player.playbackRate) ? player.playbackRate : null};
    };
    const dispatch = input => {
      const checkingExport = ['checkPdfLink','startBlobPdf','readBlobPdf'].includes(input.action);
      const protectedPage = protectedTree(checkingExport);
      if (protectedPage) {
        observed = null;
        blobPdf = null;
        if (checkingExport) return fail('PAGE_SECURITY_CHECK_INCOMPLETE');
        if (protectedPage === 'payment') return {paymentProtected: true};
        if (protectedPage === 'login' || protectedPage === 'challenge') return ['observe','observeBoundMedia','pauseBoundMedia'].includes(input.action)
          ? (protectedPage === 'challenge' ? {url: location.origin, loginRequired: true, ownerChallenge: true}
            : {url: carriesAuthContext(location.href) ? location.origin : location.href, loginRequired: true}) : fail('SNAPSHOT_STALE');
        return fail('PAGE_SECURITY_CHECK_INCOMPLETE');
      }
      if (input.action === 'observe') {
        observed = {id: input.snapshotId, ...collect()};
        return {...observed.page, elements: observed.controls.map(observationControl),
          navigation: observed.navigation,
          truncated: observed.page.truncated || observed.navigation.controlsIncomplete,
          ...(input.observeMedia ? {media: mediaEvidence()} : {})};
      }
      if (input.action === 'observeBoundMedia' || input.action === 'pauseBoundMedia') {
        if (document !== ownerDocument) return fail('SNAPSHOT_STALE');
        const pause = input.action === 'pauseBoundMedia' && location.href === input.pageUrl ? input.playerSignature : null;
        return {url: location.href, media: mediaEvidence(pause)};
      }
      const expected = observed;
      if (!expected || expected.id !== input.snapshotId) return fail('SNAPSHOT_STALE');
      if (!['checkPdfLink', 'startBlobPdf', 'readBlobPdf', 'clearBlobPdf'].includes(input.action)) {
        observed = null;
        blobPdf = null;
      }
      if ((input.needsApproval || input.approvedSnapshot !== null) && input.approvedSnapshot !== expected.id)
        return fail('APPROVAL_MISMATCH');
      const current = collect();
      const pageBinding = JSON.stringify(expected.page);
      if (document !== ownerDocument || JSON.stringify(current.page) !== pageBinding ||
          expected.controls.length !== current.controls.length ||
          !expected.controls.every((control, i) => sameControl(control, current.controls[i])))
        return fail('SNAPSHOT_STALE');

      if (input.action === 'scroll') {
        window.scrollBy(0, input.direction === 'up' ? -700 : 700);
        return {performed: true};
      }
      if (input.action === 'back') {
        history.back();
        return {performed: true};
      }

      const control = expected.controls.find(e => e.item.ref === input.ref);
      if (!control || control.item.disabled) return fail('ELEMENT_UNAVAILABLE');
      const e = control.node;
      // Scrolling or focusing can synchronously invoke page code. Recheck before dispatch as well.
      const stillCurrent = () => document === ownerDocument && e.getRootNode() === ownerDocument &&
        e.matches(selector) && visible(e) && JSON.stringify(page()) === pageBinding &&
        sameControl(control, describe(e, input.ref));
      switch (input.action) {
        case 'checkPdfLink':
          return stillCurrent() && e.tagName.toLowerCase() === 'a' && control.item.ruleHref === input.href
            ? {current: true} : fail('SNAPSHOT_STALE');
        case 'startBlobPdf': {
          if (!stillCurrent() || control.item.ruleHref !== input.href) return fail('SNAPSHOT_STALE');
          const url = new URL(input.href);
          if (url.protocol !== 'blob:' || url.origin !== location.origin) return fail('URL_NOT_ALLOWED');
          const capture = {id: input.transferId, bytes: null, failed: false};
          blobPdf = capture;
          fetch(url.href).then(async response => {
            const reader = response.body?.getReader();
            if (!response.ok || !reader) throw new Error();
            const parts = [];
            let size = 0;
            try {
              while (true) {
                const {done, value} = await reader.read();
                if (done) break;
                size += value.length;
                if (size > 10 * 1024 * 1024 || blobPdf !== capture) throw new Error();
                parts.push(value);
              }
              if (size < 5) throw new Error();
              const bytes = new Uint8Array(size);
              let offset = 0;
              for (const part of parts) { bytes.set(part,offset); offset += part.length; }
              capture.bytes = bytes;
            } finally {
              await reader.cancel().catch(() => {});
              reader.releaseLock();
            }
          }).catch(() => { capture.failed = true; });
          return {started: true};
        }
        case 'readBlobPdf': {
          if (!stillCurrent() || blobPdf?.id !== input.transferId || blobPdf.failed) return fail('SNAPSHOT_STALE');
          if (!blobPdf.bytes) return {pending: true};
          if (!Number.isInteger(input.offset) || input.offset < 0 || input.offset >= blobPdf.bytes.length)
            return fail('ELEMENT_UNAVAILABLE');
          const chunk = blobPdf.bytes.subarray(input.offset, input.offset + 192 * 1024);
          let packet = '';
          for (let i=0; i<chunk.length; i+=4096) packet += String.fromCharCode(...chunk.subarray(i,i+4096));
          return {total:blobPdf.bytes.length, chunk:btoa(packet)};
        }
        case 'clearBlobPdf':
          if (blobPdf?.id === input.transferId) blobPdf = null;
          return {cleared:true};
        case 'click':
          e.scrollIntoView({block:'center', inline:'nearest', behavior:'instant'});
          if (!stillCurrent()) return fail('SNAPSHOT_STALE');
          if (!receivesClick(e)) return fail('ELEMENT_OBSCURED');
          if (input.ruleHref !== null && input.ruleHref !== undefined) {
            if (control.item.ruleHref !== input.ruleHref)
              return fail('SNAPSHOT_STALE');
            location.assign(input.ruleHref);
            break;
          }
          e.click();
          break;
        case 'prepareTrustedTap': {
          e.scrollIntoView({block:'center', inline:'nearest', behavior:'instant'});
          if (!stillCurrent()) return fail('SNAPSHOT_STALE');
          if (!receivesClick(e)) return fail('ELEMENT_OBSCURED');
          const rect = e.getBoundingClientRect();
          const left = Math.max(0, rect.left), right = Math.min(innerWidth, rect.right);
          const top = Math.max(0, rect.top), bottom = Math.min(innerHeight, rect.bottom);
          if (left >= right || top >= bottom) return fail('ELEMENT_OBSCURED');
          const x = (left + right) / 2, y = (top + bottom) / 2;
          const hit = document.elementFromPoint(x, y);
          if (hit !== e && !e.contains(hit)) return fail('ELEMENT_OBSCURED');
          return {trustedTap: {x, y, viewportWidth:innerWidth}};
        }
        case 'type': {
          e.scrollIntoView({block:'center'});
          e.focus();
          if (!stillCurrent()) return fail('SNAPSHOT_STALE');
          if (e.isContentEditable) e.innerText = input.text;
          else {
            const proto = e instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
            Object.getOwnPropertyDescriptor(proto, 'value').set.call(e, input.text);
          }
          e.dispatchEvent(new Event('input', {bubbles:true}));
          e.dispatchEvent(new Event('change', {bubbles:true}));
          break;
        }
        case 'select': {
          const index = control.item.options.indexOf(input.text);
          if (index !== control.item.options.lastIndexOf(input.text)) return fail('OPTION_UNKNOWN');
          if (index < 0 || control.options[index].matches(':disabled')) return fail('OPTION_UNKNOWN');
          e.selectedIndex = index;
          e.dispatchEvent(new Event('change', {bubbles:true}));
          break;
        }
        case 'press_enter':
          e.focus();
          if (!stillCurrent()) return fail('SNAPSHOT_STALE');
          for (const event of ['keydown','keypress','keyup'])
            e.dispatchEvent(new KeyboardEvent(event, {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
          if (control.form && !control.form.querySelector('[type=submit]')) {
            // A key listener may already have executed. A changed form cannot receive a fallback submission.
            if (!stillCurrent()) return fail('ACTION_OUTCOME_UNKNOWN');
            control.form.requestSubmit();
          }
          break;
        default:
          return fail('ACTION_UNKNOWN');
      }
      return {performed: true};
    };
    Object.defineProperty(ownerDocument, request.key, {value: dispatch});
  }
  return ownerDocument[request.key](request);
}
