const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../public/app-web-agent.js'), 'utf8');

function fixture() {
  const effects = [];
  const location = {origin: 'https://fixture.example.test', href: 'https://fixture.example.test/details', assign(url) { effects.push(url); }};
  const view = {innerWidth: 800, innerHeight: 600, getComputedStyle: node => ({display: node.hidden ? 'none' : 'block', visibility: 'visible'})};
  const makeDocument = () => ({
    nodes: [],
    elementFromPoint() { return this.nodes[0]; },
    title: 'Fixture',
    defaultView: view,
    body: {innerText: 'Synthetic details'},
    querySelectorAll(selector) {
      if (selector === 'video,audio') return this.nodes.filter(node => ['VIDEO','AUDIO'].includes(node.tagName));
      if (selector === 'iframe,frame') return this.nodes.filter(node => ['IFRAME','FRAME'].includes(node.tagName));
      if (selector === 'input:not([type=hidden]),select,textarea') return this.nodes.filter(node =>
        ['INPUT','SELECT','TEXTAREA'].includes(node.tagName) && node.type !== 'hidden');
      if (selector === 'input[type=password]' || selector === 'input[type=password],input[autocomplete=one-time-code]') return this.nodes.filter(node => node.tagName==='INPUT' && node.type==='password');
      return this.nodes.filter(node => !['IFRAME','FRAME'].includes(node.tagName));
    },
  });
  const context = vm.createContext({
    document: makeDocument(), location, innerHeight: 600, URL, Uint8Array,
    btoa: value => Buffer.from(value, "binary").toString("base64"),
    getComputedStyle: node => ({display: node.hidden ? 'none' : 'block', visibility: 'visible'}),
    window: {scrollBy(...position) { effects.push(position); }},
    history: {back() { effects.push('back'); }},
    Event: class { constructor(type) { this.type = type; } },
  });
  context.KeyboardEvent = context.Event;
  class Input {
    constructor(label, tag = 'BUTTON') {
      this.tagName = tag;
      this.innerText = label;
      this.type = tag === 'INPUT' ? 'text' : 'button';
      this.isConnected = true;
      this.ownerDocument = context.document;
      this.attrs = {};
      this.listeners = {};
      this._value = '';
    }
    getAttribute(name) { return this.attrs[name] ?? null; }
    hasAttribute(name) { return Object.hasOwn(this.attrs, name); }
    closest(tag) { return tag === 'form' ? this.enclosingForm ?? null : null; }
    matches(query) { return query.includes(':disabled') ? !!this.disabled : !this.noLongerControl; }
    getRootNode() { return this.isConnected ? this.ownerDocument : this; }
    getClientRects() { return this.hidden ? [] : [this.getBoundingClientRect()]; }
    getBoundingClientRect() { return {width: 80, height: 25, left: 10, right: 90, top: 10, bottom: 35}; }
    contains(node) { return node === this; }
    scrollIntoView() { this.onScroll?.(); }
    focus() { this.onFocus?.(); }
    click() { effects.push(this); }
    dispatchEvent(event) { effects.push(event.type); this.onEvent?.(event); }
    addEventListener(name, listener) { this.listeners[name] = listener; }
    get value() { return this._value; }
    set value(value) { this._value = value; }
  }
  context.HTMLInputElement = context.HTMLTextAreaElement = Input;
  context.HTMLMediaElement = Input;
  view.HTMLMediaElement = Input;
  function invoke(input) {
    return vm.runInContext('(' + source + ')(' + JSON.stringify({
      key: 'fixture-binding', snapshotId: 'snapshot-1', ref: 'e1', approvedSnapshot: null,
      ...input,
    }) + ')', context);
  }
  const button = new Input('Open details');
  context.document.nodes = [button];
  return {context, effects, button, invoke, Input, makeDocument};
}

test('observes content controls ahead of noisy menus and binds the row to its action', () => {
  const {context, effects, invoke, Input} = fixture();
  const nav = Array.from({length: 140}, (_, i) => new Input('Section ' + i));
  const next = new Input('Continue');
  const row = {innerText: 'Process fixture A     29.3%'};
  const content = {};
  next.closest = selector => selector === 'tr,[role=row],li' ? row : selector.startsWith('main') ? content : null;
  next.getBoundingClientRect = () => ({width: 80, height: 28, left: 10, right: 90, top: 670, bottom: 698});
  context.document.scrollingElement = {scrollTop: 20, scrollHeight: 1600};
  context.document.nodes = [...nav, next];
  const page = invoke({action:'observe'});
  assert.equal(page.elements.length, 120);
  assert.equal(page.elements[0].label, 'Continue');
  assert.equal(page.elements[0].nearby, 'Process fixture A 29.3%');
  assert.equal(page.elements[0].position, 'below_viewport');
  assert.equal(page.navigation.canScrollDown, true);
  assert.equal(page.navigation.controlsIncomplete, true);
  row.innerText = 'Different target B 0%';
  assert.equal(invoke({action:'click'}).error, 'SNAPSHOT_STALE');
  assert.deepEqual(effects, []);
});

test('reads the timeline of a static muted player without collecting audio or media URLs', () => {
  const {context, effects, invoke, Input} = fixture();
  const media = new Input('Static lesson','VIDEO');
  Object.assign(media,{currentSrc:'https://private.example.test/secret-stream',currentTime:1,
    duration:60,paused:false,ended:false,seeking:false,readyState:4,playbackRate:1,muted:true,volume:0});
  context.document.nodes=[media];
  const options = {action:'observe', observeMedia:true, snapshotId:'a'.repeat(32)};
  const first = invoke(options).media;
  media.currentTime=3;
  const second = invoke(options).media;
  assert.equal(first.playerId,second.playerId);
  assert.equal(second.positionMs-first.positionMs,2000);
  assert.equal(second.paused,false);
  assert.equal(JSON.stringify(second).includes(media.currentSrc),false);
  assert.equal('muted' in second,false);
  media.listeners.seeking();
  assert.equal(invoke(options).media.epoch,second.epoch+1);
  media.tagName='AUDIO';
  media.hidden=true;
  assert.equal(invoke(options).media.status,'observed');
  context.document.nodes.push(Object.assign(new Input('Other','AUDIO'),{currentSrc:media.currentSrc}));
  assert.equal(invoke(options).media.status,'multiple_players');
  assert.deepEqual(effects,[]);
});

test('uses referenced labels without publishing the contents of a prefilled input', () => {
  const {context, invoke, Input} = fixture();
  const field = new Input('', 'INPUT');
  field.attrs['aria-labelledby'] = 'label';
  field.value = 'prefilled fixture text';
  context.document.getElementById = id => id === 'label' ? {textContent: '검색 범위'} : null;
  context.document.nodes = [field, new Input('', 'IFRAME')];
  const page = invoke({action:'observe'});
  assert.equal(page.elements[0].label, '검색 범위');
  assert.equal(page.navigation.hasNestedContent, true);
  assert.equal(JSON.stringify(page).includes(field.value), false);
});

test('a visible password form returns only authentication metadata', () => {
  const {context, effects, invoke, Input} = fixture();
  const user = new Input('', 'INPUT');
  user.value = 'fixture-account-never-in-snapshot';
  const secret = new Input('', 'INPUT');
  secret.type = 'password';
  secret.value = 'fixture-password-never-in-snapshot';
  context.document.nodes = [user, secret];
  const page = invoke({action:'observe',observeMedia:true});
  assert.equal(page.loginRequired,true);
  assert.equal(page.elements,undefined);
  assert.equal(page.text,undefined);
  assert.equal(JSON.stringify(page).includes(user.value),false);
  assert.equal(JSON.stringify(page).includes(secret.value),false);
  assert.equal(invoke({action:'click'}).error,'SNAPSHOT_STALE');
  assert.deepEqual(effects,[]);
});

test('observes a single same-origin frame player and invalidates replacement evidence', () => {
  const {context, effects, invoke, Input, makeDocument} = fixture();
  const frame = new Input('Lesson frame', 'IFRAME');
  const frameDocument = makeDocument();
  class FrameMedia extends Input {}
  frameDocument.defaultView = {...frameDocument.defaultView, HTMLMediaElement: FrameMedia};
  const makePlayer = () => Object.assign(new FrameMedia('', 'VIDEO'), {
    ownerDocument: frameDocument, currentSrc: 'https://fixture.example.test/private-stream',
    currentTime: 1, duration: 4, paused: false, ended: false, seeking: false, readyState: 4, playbackRate: 1,
  });
  const player = makePlayer();
  frame.contentDocument = frameDocument;
  frameDocument.nodes = [player];
  context.document.nodes = [frame];
  const read = () => invoke({action: 'observe', observeMedia: true, snapshotId: 'a'.repeat(32)}).media;
  const first = read();
  assert.equal(first.status, 'observed');
  player.currentTime = 4;
  player.ended = true;
  assert.equal(read().playerId, first.playerId);
  assert.equal(read().ended, true);
  assert.equal(JSON.stringify(read()).includes(player.currentSrc), false);
  frameDocument.nodes.push(makePlayer());
  assert.equal(read().status, 'multiple_players');
  frameDocument.nodes = [makePlayer()];
  assert.notEqual(read().playerId, first.playerId);
  frame.contentDocument = null;
  assert.equal(read().status, 'frame_unavailable');
  assert.deepEqual(effects, []);
});

test('a navigation rule follows only the exact observed link and cannot replay it', () => {
  const {context, effects, invoke, Input} = fixture();
  const link = new Input('Product details','A');
  link.href = 'https://fixture.example.test/product';
  context.document.nodes = [link];
  assert.equal(invoke({action:'observe'}).elements[0].ruleHref,link.href);
  assert.equal(invoke({action:'click',ruleHref:link.href+'/other'}).error,'SNAPSHOT_STALE');
  invoke({action:'observe'});
  assert.equal(invoke({action:'click',ruleHref:link.href}).performed,true);
  assert.equal(invoke({action:'click',ruleHref:link.href}).error,'SNAPSHOT_STALE');
  assert.deepEqual(effects,[link.href]);
  link.attrs.download = '';
  assert.equal(invoke({action:'observe'}).elements[0].ruleHref,undefined);
  assert.equal(invoke({action:'click',ruleHref:link.href}).error,'SNAPSHOT_STALE');
  assert.deepEqual(effects,[link.href]);
});

test('a same-looking replacement after observation receives no click', () => {
  const {context, effects, button, invoke, Input} = fixture();
  assert.equal(invoke({action:'observe'}).elements[0].ref, 'e1');
  button.isConnected = false;
  context.document.nodes = [new Input(button.innerText)];
  assert.equal(invoke({action:'click'}).error, 'SNAPSHOT_STALE');
  assert.deepEqual(effects, []);
});

test('a changed URL, same-URL reload, or changed page text refuses navigation', () => {
  for (const change of [
    f => { f.context.location.href += '#next'; },
    f => { f.context.document = f.makeDocument(); f.context.document.nodes = [new f.Input(f.button.innerText)]; },
    f => { f.context.document.body.innerText = 'Different conditions'; },
  ]) {
    const f = fixture();
    f.invoke({action:'observe'});
    change(f);
    assert.equal(f.invoke({action:'back'}).error, 'SNAPSHOT_STALE');
    assert.deepEqual(f.effects, []);
  }
});

test('the same node changing destination or disabled state invalidates a snapshot', () => {
  for (const change of [
    e => { e.href = 'https://fixture.example.test/other'; },
    e => { e.disabled = true; },
  ]) {
    const {effects, button, invoke} = fixture();
    button.href = 'https://fixture.example.test/initial';
    invoke({action:'observe'});
    change(button);
    assert.equal(invoke({action:'click'}).error, 'SNAPSHOT_STALE');
    assert.deepEqual(effects, []);
  }
});

test('required approval binds the current snapshot and dispatches once', () => {
  const {effects, button, invoke} = fixture();
  for (const approvedSnapshot of [null, 'older-snapshot']) {
    invoke({action:'observe'});
    assert.equal(invoke({action:'click', needsApproval:true, approvedSnapshot}).error, 'APPROVAL_MISMATCH');
  }
  invoke({action:'observe'});
  assert.equal(invoke({action:'click', needsApproval:true, approvedSnapshot:'snapshot-1'}).performed, true);
  assert.equal(invoke({action:'click', needsApproval:true, approvedSnapshot:'snapshot-1'}).error, 'SNAPSHOT_STALE');
  assert.deepEqual(effects, [button]);
});

test('scrolling or focusing before dispatch cannot redirect the action', () => {
  for (const action of ['click', 'type', 'press_enter']) {
    const {context, effects, button, invoke, Input} = fixture();
    const node = action === 'click' ? button : new Input('Search', 'INPUT');
    context.document.nodes = [node];
    const replace = () => {
      node.isConnected = false;
      context.document.nodes = [new Input(node.innerText, node.tagName)];
    };
    if (action === 'click') node.onScroll = replace;
    else node.onFocus = replace;
    invoke({action:'observe'});
    assert.equal(invoke({action, text:'synthetic query'}).error, 'SNAPSHOT_STALE');
    assert.equal(node.value, '');
    assert.deepEqual(effects, []);
  }
});

test('the observed control can become hidden before the click is dispatched', () => {
  const {effects, button, invoke} = fixture();
  button.onScroll = () => { button.hidden = true; };
  invoke({action:'observe'});
  assert.equal(invoke({action:'click'}).error, 'SNAPSHOT_STALE');
  assert.deepEqual(effects, []);
});

test('option values are private to the comparison and a changed value cannot be selected', () => {
  const {context, effects, invoke, Input} = fixture();
  const select = new Input('Filter', 'SELECT');
  const option = {text: 'Newest', value: 'private-queue-id', matches() { return false; }};
  select.options = [option];
  context.document.nodes = [select];
  const snapshot = invoke({action:'observe'});
  assert.equal(snapshot.elements[0].options[0], 'Newest');
  assert.equal(JSON.stringify(snapshot).includes(option.value), false);
  option.value = 'different-queue-id';
  assert.equal(invoke({action:'select', text:'Newest'}).error, 'SNAPSHOT_STALE');
  assert.deepEqual(effects, []);
});

test('leaves a selection unchanged when the label is ambiguous', () => {
  const {context, effects, invoke, Input} = fixture();
  const select = new Input('Filter', 'SELECT');
  select.options = ['first','second'].map(value => ({text:'Same label', value, matches() { return false; }}));
  select.selectedIndex = -1;
  context.document.nodes = [select];
  invoke({action:'observe'});
  assert.equal(invoke({action:'select', text:'Same label'}).error, 'OPTION_UNKNOWN');
  assert.equal(select.selectedIndex, -1);
  assert.deepEqual(effects, []);
});

test('a key handler changing the form leaves its result unknown and skips fallback submit', () => {
  const {context, effects, invoke, Input} = fixture();
  const input = new Input('Search', 'INPUT');
  let fallback = false;
  input.form = {
    action: 'https://fixture.example.test/filters',
    querySelector() { return null; },
    requestSubmit() { fallback = true; },
  };
  input.onEvent = () => { input.form.action += '/next'; };
  context.document.nodes = [input];
  invoke({action:'observe'});
  assert.equal(invoke({action:'press_enter'}).error, 'ACTION_OUTCOME_UNKNOWN');
  assert.ok(effects.includes('keydown'));
  assert.equal(fallback, false);
});

test('typing and selection still dispatch against unchanged controls', () => {
  const {context, effects, invoke, Input} = fixture();
  const input = new Input('Search', 'INPUT');
  const select = new Input('Filter', 'SELECT');
  select.options = [{text: 'Newest', value: 'new', matches() { return false; }}];
  context.document.nodes = [input, select];
  invoke({action:'observe'});
  assert.equal(invoke({action:'type', text:'synthetic query'}).performed, true);
  assert.equal(input.value, 'synthetic query');
  invoke({action:'observe', snapshotId:'snapshot-2'});
  assert.equal(invoke({action:'select', snapshotId:'snapshot-2', ref:'e2', text:'Newest'}).performed, true);
  assert.equal(select.selectedIndex, 0);
  assert.deepEqual(effects, ['input', 'change', 'change']);
});

test('scroll and back operate on the unchanged observed page', () => {
  const {effects, invoke} = fixture();
  invoke({action:'observe'});
  assert.equal(invoke({action:'scroll', direction:'up'}).performed, true);
  invoke({action:'observe', snapshotId:'snapshot-2'});
  assert.equal(invoke({action:'back', snapshotId:'snapshot-2'}).performed, true);
  assert.deepEqual(effects, [[0, -700], 'back']);
});

test('PDF source revalidation never clicks and rejects a moved link or replaced document', () => {
  const {context,effects,invoke,Input,makeDocument}=fixture();
  const link=new Input('Original document','A');
  link.href='https://fixture.example.test/file.pdf';
  context.document.nodes=[link];
  const check=()=>invoke({action:'checkPdfLink',href:'https://fixture.example.test/file.pdf'});
  invoke({action:'observe'});
  assert.equal(check().current,true);
  assert.equal(check().current,true);
  link.href='https://fixture.example.test/another.pdf';
  assert.equal(check().error,'SNAPSHOT_STALE');
  context.document=makeDocument();
  assert.equal(check().error,'SNAPSHOT_STALE');
  assert.deepEqual(effects,[]);
});

test('copies a same-origin observed PDF blob and rejects an unbound target', async () => {
  const {context, invoke, Input, effects} = fixture();
  const link = new Input('Saved PDF', 'A');
  link.attrs.download = 'issued.pdf';
  link.href = 'blob:https://fixture.example.test/document';
  context.document.nodes = [link];
  context.fetch = async href => {
    assert.equal(href, link.href);
    const bytes = new Uint8Array(Buffer.from('%PDF-1.7 fixture'));
    let sent = false;
    return { ok:true, body:{ getReader:() => ({
      async read() { if (sent) return {done:true}; sent = true; return {done:false, value:bytes}; },
      async cancel(){}, releaseLock(){}
    }) }};
  };
  const page = invoke({action:'observe'});
  const input = {ref:page.elements[0].ref, transferId:'test-transfer'};
  assert.equal(invoke({...input, action:'startBlobPdf', href:'blob:https://other.test/doc'}).error,'SNAPSHOT_STALE');
  assert.equal(invoke({...input, action:'startBlobPdf', href:link.href}).started,true);
  await new Promise(resolve => setImmediate(resolve));
  const reply = invoke({...input, action:'readBlobPdf', offset:0});
  assert.equal(Buffer.from(reply.chunk,'base64').toString(),'%PDF-1.7 fixture');
  assert.equal(effects.length,0);
  assert.equal(invoke({...input, action:'clearBlobPdf'}).cleared,true);
  assert.equal(invoke({...input, action:'readBlobPdf', offset:0}).error,'SNAPSHOT_STALE');
});

test('protects payment fields before the browser can observe or reuse an action', () => {
  const {context, effects, invoke, Input} = fixture();
  assert.ok(invoke({action:'observe'}).elements);
  const card = new Input('', 'INPUT');
  card.autocomplete = 'section-checkout cc-number';
  card.value = '4111111111111111';
  context.document.nodes.push(card);
  assert.deepEqual(JSON.parse(JSON.stringify(invoke({action:'observe'}))), {paymentProtected:true});
  assert.deepEqual(JSON.parse(JSON.stringify(invoke({action:'click'}))), {paymentProtected:true});
  assert.equal(invoke({action:'securityCheck'}).safe, false);
  assert.equal(effects.length, 0);
});

test('permits PDF export only when every frame can be checked', () => {
  const {context, invoke, Input, makeDocument}=fixture();
  const link=new Input('Document','A');
  link.href='https://fixture.example.test/file.pdf';
  const frame=new Input('', 'IFRAME');
  const child=makeDocument();
  child.readyState='complete';
  frame.contentDocument=child;
  context.document.nodes=[link,frame];
  invoke({action:'observe'});
  const check=()=>invoke({action:'checkPdfLink',href:link.href});
  assert.equal(invoke({action:'securityCheck'}).safe,true);
  assert.equal(check().current,true);
  child.nodes=[Object.assign(new Input('', 'INPUT'),{autocomplete:'cc-number'})];
  assert.equal(invoke({action:'securityCheck'}).safe,false);
  assert.equal(check().error,'PAGE_SECURITY_CHECK_INCOMPLETE');
  frame.contentDocument=null;
  assert.equal(invoke({action:'securityCheck'}).safe,false);
  assert.equal(check().error,'PAGE_SECURITY_CHECK_INCOMPLETE');
  assert.ok(invoke({action:'observe'}).elements);
});

test('blocks unmasked card text but allows masked receipts', () => {
  const {context, invoke} = fixture();
  assert.equal(invoke({action:'securityCheck'}).safe, true);
  context.document.body.innerText = '카드 4111 1111 1111 1111';
  assert.equal(invoke({action:'observe'}).paymentProtected, true);
  assert.equal(invoke({action:'securityCheck'}).safe, false);
  context.document.body.innerText = '카드 **** **** **** 1111';
  assert.equal(invoke({action:'securityCheck'}).safe, true);
  assert.ok(invoke({action:'observe'}).elements);
});
