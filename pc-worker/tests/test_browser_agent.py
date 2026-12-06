import base64, os, sys, tempfile, unittest
from unittest.mock import Mock, patch
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'deployed'))
import browser_agent as b


class BrowserStartup(unittest.TestCase):
    def test_loopback_port_must_match_the_owned_browser_endpoint(self):
        with tempfile.TemporaryDirectory() as profile:
            agent = b.BrowserAgent(profile=profile)
            expected = "ws://127.0.0.1:8123/devtools/browser/expected"
            (agent.profile / "DevToolsActivePort").write_text("8123\n/devtools/browser/expected\n", encoding="ascii")
            for remote, port in ((expected, 8123), (expected.replace("expected", "other"), None)):
                with self.subTest(port=port):
                    with patch.object(agent, "_devtools_json", return_value={"webSocketDebuggerUrl": remote}):
                        self.assertEqual(port, agent._port())

    def test_devtools_http_stays_on_loopback_and_does_not_follow_redirects(self):
        with patch.object(b.http.client, "HTTPConnection") as connection:
            response = connection.return_value.getresponse.return_value
            response.status = 302
            with self.assertRaisesRegex(OSError, "DEVTOOLS_HTTP_FAILED"):
                b.BrowserAgent._devtools_json(8123, "/json/version")
            connection.assert_called_once_with("127.0.0.1", 8123, timeout=5)
            connection.return_value.request.assert_called_once_with("GET", "/json/version")
            response.read.assert_not_called()
            connection.return_value.close.assert_called_once()

    def test_waits_for_existing_launcher_without_spawning_during_port_delay(self):
        agent = b.BrowserAgent(profile="unused")
        process = Mock()
        process.poll.return_value = None
        agent.process = process
        url = "ws://127.0.0.1:8123/devtools/page/fixture"
        response = [{"type": "page", "webSocketDebuggerUrl": url}]
        with (patch.object(agent, "_port", side_effect=[None, 8123]), patch.object(b.time, "sleep"),
              patch.object(b.subprocess, "Popen") as spawn, patch.object(b, "_Page") as page,
              patch.object(agent, "_devtools_json", return_value=response)):
            agent._ensure()
        spawn.assert_not_called()
        page.assert_called_once_with(url)
        self.assertIs(agent.process, process)

    def test_reuses_ready_profile_after_its_windows_launcher_exits(self):
        agent = b.BrowserAgent(profile="unused")
        agent.process = Mock()
        agent.process.poll.return_value = 0
        url = "ws://127.0.0.1:8123/devtools/page/fixture"
        response = [{"type": "page", "webSocketDebuggerUrl": url}]
        with (patch.object(agent, "_port", return_value=8123), patch.object(b.subprocess, "Popen") as spawn,
              patch.object(b, "_Page") as page,
              patch.object(agent, "_devtools_json", return_value=response)):
            agent._ensure()
        spawn.assert_not_called()
        page.assert_called_once_with(url)

    def test_connection_timeout_keeps_the_existing_launcher_owned(self):
        agent = b.BrowserAgent(profile="unused")
        process = Mock()
        process.poll.return_value = None
        agent.process = process
        with (patch.object(agent, "_port", return_value=None), patch.object(b.time, "monotonic", side_effect=[0, 21]),
              patch.object(b.subprocess, "Popen") as spawn):
            with self.assertRaises(b.BrowserError) as raised:
                agent._ensure()
        self.assertEqual("BROWSER_START_FAILED", raised.exception.code)
        spawn.assert_not_called()
        self.assertIs(agent.process, process)

    def test_published_port_gets_one_bounded_grace_period_without_relaunch(self):
        for late_port in (8123, None):
            with self.subTest(late_port=late_port), tempfile.TemporaryDirectory() as profile:
                agent = b.BrowserAgent(profile=profile)
                agent.process = process = Mock()
                process.poll.return_value = None
                (agent.profile / "DevToolsActivePort").write_text("8123\n/devtools/browser/fixture\n", encoding="ascii")
                url = "ws://127.0.0.1:8123/devtools/page/fixture"
                response = [{"type": "page", "webSocketDebuggerUrl": url}]
                with (patch.object(agent, "_port", side_effect=[None, late_port]),
                      patch.object(b.time, "monotonic", side_effect=[0, 21, 21, 21.1, 28]),
                      patch.object(b.time, "sleep"), patch.object(b.subprocess, "Popen") as spawn,
                      patch.object(b, "_Page") as page, patch.object(agent, "_devtools_json", return_value=response)):
                    if late_port is not None:
                        agent._ensure()
                        page.assert_called_once_with(url)
                    else:
                        with self.assertRaises(b.BrowserError) as raised:
                            agent._ensure()
                        self.assertEqual("BROWSER_START_FAILED", raised.exception.code)
                        page.assert_not_called()
                spawn.assert_not_called()
                self.assertIs(agent.process, process)

    def test_new_launcher_can_publish_its_first_port_after_the_normal_wait(self):
        with tempfile.TemporaryDirectory() as profile:
            agent = b.BrowserAgent(profile=profile)
            process = Mock()
            process.poll.return_value = None
            url = "ws://127.0.0.1:8123/devtools/page/fixture"
            response = [{"type": "page", "webSocketDebuggerUrl": url}]
            with (patch.object(agent, "_chrome", return_value="fixture-chromium"),
                  patch.object(b.subprocess, "Popen", return_value=process) as spawn,
                  patch.object(agent, "_wait_for_port", side_effect=[None, 8123]) as wait,
                  patch.object(b, "_Page") as page, patch.object(agent, "_devtools_json", return_value=response)):
                agent._ensure()
            self.assertEqual([20, 15], [call.args[0] for call in wait.call_args_list])
            spawn.assert_called_once()
            page.assert_called_once_with(url)
            self.assertIs(agent.process, process)


class WorkSessions(unittest.TestCase):
    def test_unrelated_work_continues_while_another_profile_is_closing(self):
        from concurrent.futures import ThreadPoolExecutor
        from threading import Event

        for expire in (False, True):
            with self.subTest(expire=expire), ThreadPoolExecutor(3) as executor:
                now = [0]
                sessions = b.BrowserWorkSessions(factory=Mock, limit=2, idle_seconds=10, clock=lambda: now[0])
                a, active = '1' * 64, '2' * 64
                started, finish = Event(), Event()
                def close():
                    started.set()
                    finish.wait(5)
                def read(work, create=False):
                    with sessions.borrow('owner', work, create=create) as page:
                        return page
                read(a, True).dispose.side_effect = close
                now[0] = 9
                other = read(active, True)
                now[0] = 11
                closing = executor.submit(read, '3' * 64, True) if expire else executor.submit(sessions.release, 'owner', a)
                try:
                    self.assertTrue(started.wait(2))
                    self.assertIs(other, executor.submit(read, active).result(timeout=1))
                finally:
                    finish.set()
                closing.result(timeout=2)
                with self.assertRaisesRegex(b.BrowserError, 'BROWSER_WORK_SESSION_GONE'):
                    read(a)

    def test_retiring_profile_keeps_its_slot_until_cleanup_even_if_cleanup_fails(self):
        from concurrent.futures import ThreadPoolExecutor, TimeoutError
        from threading import Event

        factory = Mock(side_effect=[Mock(), Mock()])
        pool = b.BrowserWorkSessions(factory=factory, limit=1)
        with pool.borrow('owner', '1' * 64, create=True) as original:
            entered, finish = Event(), Event()
            def fail_close():
                entered.set()
                finish.wait(5)
                raise OSError('cleanup error')
            original.dispose.side_effect = fail_close
        def open_other():
            with pool.borrow('owner', '2' * 64, create=True) as other:
                return other
        with ThreadPoolExecutor(2) as executor:
            closing = executor.submit(pool.release, 'owner', '1' * 64)
            try:
                self.assertTrue(entered.wait(2))
                next_work = executor.submit(open_other)
                with self.assertRaises(TimeoutError):
                    next_work.result(timeout=0.1)
                self.assertEqual(1, factory.call_count)
            finally:
                finish.set()
            with self.assertRaises(OSError):
                closing.result(timeout=2)
            self.assertIsNot(original, next_work.result(timeout=2))
        pool.dispose()

    def test_element_identity_and_context_are_part_of_the_snapshot(self):
        url = 'https://fixture.example/'
        item = {'ref': 'e1', 'tag': 'button', 'label': 'Details',
                'identity': 'document:1', 'nearby': 'Row A', 'disabled': False}
        digest = b.signature(url, [item])
        for change in ({'identity': 'document:2'}, {'nearby': 'Row B'}, {'disabled': True}):
            with self.subTest(change=change):
                self.assertNotEqual(digest, b.signature(url, [{**item, **change}]))

    def test_missing_optional_session_marker_preserves_captured_pdf(self):
        target = 'https://www.kairb.org/cme/sample.pdf'
        encoded_pdf = b.base64.b64encode(b'%PDF-1.7 fixture').decode()
        class Page:
            def evaluate(self, expression, timeout):
                if expression == b.KAIRB_SIGNED_IN:
                    raise TimeoutError()
                return encoded_pdf

        browser = b.BrowserAgent(profile='unused')
        browser.page = Page()
        browser.snapshot = {'id': 'fixture', 'pdfTargets': {'e1': target}}
        browser._read = lambda: {'snapshotId': 'fixture', 'url': b.KAIRB_COMPLETED}
        self.assertEqual(browser.save_pdf({'snapshotId':'fixture','ref':'e1'}), {
            'pdfBase64': encoded_pdf, 'sourceSha256': b.hashlib.sha256(target.encode()).hexdigest()})

    def test_same_work_restores_page_without_observing_other_work_or_owner(self):
        class Browser:
            def __init__(self):
                self.page = None
                self.closed = False

            def dispose(self):
                self.closed = True

        sessions = b.BrowserWorkSessions(factory=Browser, limit=2)
        first, second = 'a' * 64, 'b' * 64
        with sessions.borrow('owner', first, create=True) as original:
            original.page = 'course'
            with sessions.borrow('owner', second, create=True) as other:
                other.page = 'search'
                with self.assertRaises(b.BrowserError):
                    sessions.release('owner', first)
        with self.assertRaises(b.BrowserError):
            with sessions.borrow('other-owner', first, create=False):
                self.fail('Work from another owner was exposed')
        with sessions.borrow('owner', first, create=False) as reopened:
            self.assertIs(reopened, original)
            self.assertEqual(reopened.page, 'course')
        self.assertEqual(sessions.release('owner', second), {'closed': True})
        self.assertTrue(other.closed)
        self.assertFalse(original.closed)
        sessions.dispose()


@unittest.skipUnless(os.getenv('ZIPHAP_CHROMIUM_WORKFLOW_TEST') == '1', 'requires local Chromium')
class ChromiumWorkflows(unittest.TestCase):
    def setUp(self):
        self.agent = b.BrowserAgent()
        self.addCleanup(self.agent.dispose)
        try:
            self.agent._ensure()
        except b.BrowserError as error:
            if error.code != "BROWSER_START_FAILED":
                raise
            process = self.agent.process
            port_file_present = (self.agent.profile / "DevToolsActivePort").is_file()
            launcher_exit = process.poll() if process is not None else "not started"
            raise AssertionError(
                f"Chromium startup timed out (port file present: {port_file_present}, launcher exit: {launcher_exit})"
            ) from error

    def open_fixture(self, html):
        page = self.agent.page
        url = 'data:text/html;base64,' + base64.b64encode(html.encode('utf-8')).decode('ascii')
        page.call('Page.navigate', {'url': url})
        self.agent._settle()
        return page

    def test_overlay_never_clicks_the_covering_control_and_target_works_after_close(self):
        page = self.open_fixture("""
            <button onclick="window.clicks++">Apply</button>
            <div id="cover" onclick="window.clicks+=100" style="position:fixed;inset:0"></div>
            <script>window.clicks=0</script>
        """)
        snapshot = page.evaluate(b.SNAPSHOT_JS)
        control = next(item for item in snapshot['elements'] if item['label'] == 'Apply')
        with self.assertRaises(b.BrowserError) as blocked:
            self.agent._click(control['ref'], control['identity'])
        self.assertEqual(blocked.exception.code, 'ELEMENT_OBSCURED')
        self.assertEqual(page.evaluate('window.clicks'), 0)
        page.evaluate('document.querySelector("#cover").remove()')
        self.agent._click(control['ref'], control['identity'])
        self.assertEqual(page.evaluate('window.clicks'), 1)

    def test_calendar_footer_survives_long_lists_and_native_date_reads_back(self):
        days = '<a href="#day" aria-disabled="true">Day</a>' * 150
        page = self.open_fixture("""
            <button>Background action</button>
            <dialog style="max-height:240px;overflow:auto"><div style="display:grid;grid-auto-rows:65px">""" + days + """</div>
            <button onclick="this.closest('dialog').close()">Apply date</button></dialog>
            <label>Date <input type="date" min="2026-12-01" value="2026-12-01"></label>
            <label>Calendar only <input readonly value="saved"></label>
            <script>document.querySelector('dialog').showModal()</script>
        """)
        modal = page.evaluate(b.SNAPSHOT_JS)
        labels = [item['label'] for item in modal['elements']]
        self.assertIn('Apply date', labels)
        self.assertNotIn('Background action', labels)
        apply = next(item for item in modal['elements'] if item['label'] == 'Apply date')
        self.agent._click(apply['ref'], apply['identity'])
        normal = page.evaluate(b.SNAPSHOT_JS)
        controls = {item['label']: item for item in normal['elements']}
        self.assertTrue(controls['Calendar only']['readOnly'])
        self.assertFalse(controls['Calendar only']['editable'])
        date = controls['Date']
        self.agent._type_native_date(date['ref'], '2026-12-05', normal, normal['url'], date['identity'])
        self.assertEqual(page.evaluate('document.querySelector("input[type=date]").value'), '2026-12-05')
        with self.assertRaises(b.BrowserError):
            self.agent._type_native_date(date['ref'], '2026-11-30', normal, normal['url'], date['identity'])
        self.assertEqual(page.evaluate('document.querySelector("input[type=date]").value'), '2026-12-05')


class Policy(unittest.TestCase):
    def test_other_origin_popup_is_not_mistaken_for_success_on_the_original_tab(self):
        agent = b.BrowserAgent(profile='unused')
        agent._settle = lambda: None
        agent._read = lambda: self.fail('Original tab is not proof of the popup result')
        original = 'https://booking.example/find'
        for destinations, expected in ((['https://payment.example/'], 'EXTERNAL_POPUP'),
                                       (['https://booking.example/next', 'https://payment.example/'], 'AMBIGUOUS_POPUP')):
            targets = [{'openerId': 'original', 'targetId': str(index), 'type': 'page', 'url': url}
                       for index, url in enumerate(destinations)]
            agent.page = type('Page', (), {'target_id':'original',
                              'call':lambda *_args, **_kwargs: {'targetInfos': targets}})()
            agent.snapshot = {'id':'old'}
            result = agent._observe_action('click', {'ref':'e1'}, {'label':'Next'}, {'original'}, original)
            self.assertEqual(result, {'error':'ACTION_OUTCOME_UNKNOWN', 'navigationError': expected, 'dataOnly':True})
            self.assertIsNone(agent.snapshot)

    def test_popup_connection_loss_does_not_read_the_opener_as_the_result(self):
        from unittest.mock import Mock

        agent = b.BrowserAgent(profile='unused')
        agent._settle = Mock()
        agent._read = Mock(side_effect=AssertionError('The opener cannot verify the popup result'))
        original = 'https://booking.example/find'
        agent.page = Mock(target_id='original')
        agent.page.call.return_value = {'targetInfos': [{
            'openerId': 'original', 'targetId': 'destination', 'type': 'page',
            'url': 'https://booking.example/next',
        }]}
        agent.page.ws.sock.getpeername.side_effect = OSError('Socket disconnected')
        agent.snapshot = {'id': 'old'}
        agent.pending = object()

        result = agent._observe_action('click', {'ref': 'e1'}, {'label': 'Next'}, {'original'}, original)

        self.assertEqual(result, {
            'error': 'ACTION_OUTCOME_UNKNOWN', 'navigationError': 'POPUP_CONNECTION_LOST', 'dataOnly': True,
        })
        self.assertIsNone(agent.snapshot)
        self.assertIsNone(agent.pending)
        agent._read.assert_not_called()

    def test_two_popup_observation_timeouts_leave_the_action_unverified(self):
        from unittest.mock import Mock

        agent = b.BrowserAgent(profile='unused')
        agent.page = Mock(target_id='original')
        agent.page.call.side_effect = b.BrowserError('DEVTOOLS_TIMEOUT', 504)
        agent._settle = Mock()
        agent._read = Mock(side_effect=AssertionError('The original tab cannot verify an unread popup'))
        agent.snapshot = {'id': 'old'}
        agent.pending = object()

        result = agent._observe_action('click', {'ref': 'e1'}, {'label': 'Next'}, {'original'},
                                       'https://booking.example/find')

        self.assertEqual(result, {
            'error': 'ACTION_OUTCOME_UNKNOWN', 'navigationError': 'POPUP_CONNECTION_LOST', 'dataOnly': True,
        })
        self.assertEqual(agent.page.call.call_count, 2)
        self.assertIsNone(agent.snapshot)
        self.assertIsNone(agent.pending)
        agent._read.assert_not_called()

    def test_missing_tab_observation_prevents_dispatch_for_public_and_approved_clicks(self):
        from unittest.mock import Mock

        for needs_approval in (False, True):
            with self.subTest(needs_approval=needs_approval):
                agent = b.BrowserAgent(profile='unused')
                agent._ensure = Mock()
                agent.process = object()
                agent.page = Mock()
                agent.page.call.side_effect = b.BrowserError('DEVTOOLS_TIMEOUT', 504)
                agent._click = Mock()
                agent.snapshot = {'id': 'old'}
                agent.pending = {'id': 'approval', 'snapshot': 'old', 'ref': 'e1'} if needs_approval else None
                request = {'action': 'click', 'snapshotId': 'old', 'ref': 'e1'}
                if needs_approval:
                    request['approvalId'] = 'approval'

                with self.assertRaisesRegex(b.BrowserError, 'SNAPSHOT_STALE'):
                    agent.act(request)

                self.assertEqual(agent.page.call.call_count, 2)
                self.assertIsNone(agent.snapshot)
                self.assertIsNone(agent.pending)
                agent._click.assert_not_called()

    def test_public_korail_lookup_block_is_not_a_transaction_receipt(self):
        known = 'https://www.korail.com/ticket/search/general'
        agent = b.BrowserAgent(profile='unused')
        agent.page = type('Page', (), {'evaluate':lambda *_args, **_kwargs: {
            'url':known, 'text':'접속 안내\nCODE : -4003', 'elements':[]}})()
        agent._settle = lambda: None
        self.assertEqual(agent._read(), {'error':'KORAIL_LOOKUP_BLOCKED', 'dataOnly':True})
        self.assertEqual(agent._observe_action('click', {'ref':'e1'}, {'label':'열차 조회'}, None, known)['error'],
                         'KORAIL_LOOKUP_BLOCKED')
        self.assertEqual(agent._observe_action('click', {'ref':'e1'}, {'label':'예약 확정', 'needsApproval':True}, None, known)['error'],
                         'ACTION_OUTCOME_UNKNOWN')

    def test_korail_network_notice_cannot_be_verified_as_a_timetable(self):
        page = {'url': 'https://www.korail.com/ticket/reserve/train-timeTable',
                'text': '서비스 이용 안내\n권장 브라우저\n네이버 클라우드 서비스 연결 확인', 'title': 'Korail timetable', 'elements': [], 'truncated': False}
        agent = b.BrowserAgent(profile='unused')
        agent._rendered_snapshot = lambda: page
        self.assertEqual(agent._read(), {'error':'KORAIL_LOOKUP_BLOCKED', 'dataOnly':True})
        page['text'] = '고속열차 시간표\n시행일 기준'
        self.assertEqual(page['text'], agent._read()['text'])

    def test_srt_automated_lookup_restriction_is_not_a_result_or_transaction_receipt(self):
        form = 'https://eticket.srail.kr/hpg/hra/01/selectScheduleList.do?pageId=TK0100000000'
        notice = {'url': 'https://eticket.srail.kr/dynaPath/fixture?pageId=TK0101011000',
                  'text': 'SRT 예약발매시스템 접속 제한 안내\n[자동화된 요청으로 감지되어 차단되었습니다.]',
                  'elements': []}
        agent = b.BrowserAgent(profile='unused')
        agent.snapshot = {'id': 'prior'}
        agent.pending = {'id': 'prior'}
        agent.page = type('Page', (), {'evaluate': lambda *_args, **_kwargs: notice})()
        agent._settle = lambda: None
        self.assertEqual(agent._read(), {'error': 'SRT_LOOKUP_BLOCKED', 'dataOnly': True})
        self.assertIsNone(agent.snapshot)
        self.assertIsNone(agent.pending)
        control = {'tag': 'input', 'label': '조회하기', 'needsApproval': False}
        self.assertEqual(agent._observe_action('click', {}, control, None, form)['error'],
                         'SRT_LOOKUP_BLOCKED')
        self.assertEqual(agent._observe_action('click', {}, control, None, form.replace('TK0100000000', 'other'))['error'],
                         'ACTION_OUTCOME_UNKNOWN')
        self.assertEqual(agent._observe_action('click', {}, {**control, 'needsApproval': True}, None, form)['error'],
                         'ACTION_OUTCOME_UNKNOWN')

    def test_only_unchanged_same_origin_link_target_proves_navigation_readback(self):
        from copy import deepcopy
        start = 'https://example.org/index'
        target = 'https://example.org/docs#method'
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        agent._settle = lambda: None
        source = {'url':start, 'title':'Index', 'text':'Index', 'truncated':False, 'elements':[
            {'ref':'e1', 'tag':'a', 'label':'Method', 'plainLink':True, 'actionBinding':[target]}]}
        current = [source]
        agent.page = type('Page', (), {'evaluate':lambda *_args, **_kwargs: deepcopy(current[0])})()
        def click(_ref, _identity):
            current[0] = {'url':target, 'title':'Method', 'text':'Verified document content',
                          'truncated':False, 'elements':[]}
        agent._click = click
        for unchanged in (True, False):
            current[0] = deepcopy(source)
            before = agent._read()
            if not unchanged:
                current[0]['elements'][0]['actionBinding'] = [start]
            action = {'snapshotId':before['snapshotId'], 'action':'click', 'ref':'e1'}
            if unchanged:
                self.assertTrue(agent.act(action)['publicNavigationReadback'])
            else:
                with self.assertRaises(b.BrowserError) as rejected:
                    agent.act(action)
                self.assertEqual(rejected.exception.code, 'SNAPSHOT_STALE')

    def test_error_document_cannot_be_used_as_a_snapshot(self):
        agent = b.BrowserAgent(profile='unused')
        agent.snapshot = {'id':'old'}
        agent.page = type('Page', (), {'evaluate':lambda *_args, **_kwargs: {
            'url':'https://example.org/missing', 'httpStatus':404, 'elements':[]}})()
        self.assertEqual(agent._read(), {'error':'HTTP_404', 'dataOnly':True})
        self.assertIsNone(agent.snapshot)
        agent._settle = lambda: None
        self.assertEqual(agent._observe_action('click', {'ref':'e1'}, {'label':'Open'}, None, 'https://example.org/start'),
                         {'error':'ACTION_OUTCOME_UNKNOWN', 'navigationError':'HTTP_404', 'dataOnly':True})

    def test_display_label_does_not_invalidate_the_observed_action_target(self):
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        observed = {'url':'https://example.org/','title':'Fixture','text':'','truncated':False,'elements':[
            {'ref':'e1','tag':'input','type':'text','editable':True,'name':'search_key','label':''},
            {'ref':'e2','tag':'button','type':'submit','label':'Open'}]}
        from copy import deepcopy
        agent.page = type('Page', (), {'evaluate':lambda self, expression, **kwargs: deepcopy(observed)})()
        agent._settle = lambda: None
        clicks = []
        agent._click = lambda ref, _identity: clicks.append(ref)
        read = agent._read()
        self.assertEqual(read['elements'][0]['label'], 'search_key')
        agent.act({'snapshotId':read['snapshotId'],'action':'click','ref':'e2'})
        self.assertEqual(clicks,['e2'])
        observed['elements'][1]['label'] = 'Different destination'
        with self.assertRaises(b.BrowserError):
            agent.act({'snapshotId':read['snapshotId'],'action':'click','ref':'e2'})
        self.assertEqual(clicks,['e2'])

    def test_registration_button_requests_approval_before_dispatch(self):
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        observed = {'url': 'https://example.org/review', 'title': '후기 작성',
                    'text': '사용자가 검토할 초안', 'truncated': False,
                    'elements': [{'ref': 'e1', 'tag': 'button', 'type': 'submit', 'label': '등록'}]}
        agent.page = type('Page', (), {'evaluate': lambda *_args, **_options: observed})()
        clicks = []
        agent._click = lambda ref, _identity: clicks.append(ref)

        page = agent._read()
        action = {'snapshotId': page['snapshotId'], 'action': 'click', 'ref': 'e1'}
        approval = agent.act(action)
        self.assertEqual('approval_required', approval['status'])
        self.assertEqual([], clicks)

        observed['text'] = '승인 화면 뒤 바뀐 초안'
        with self.assertRaisesRegex(b.BrowserError, 'SNAPSHOT_STALE'):
            agent.act(action | {'approvalId': approval['approvalId']})
        self.assertEqual([], clicks)

    def test_checkout_total_change_rejects_existing_approval_before_click(self):
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        observed = {'url': 'https://example.org/checkout', 'title': '예약 확인',
                    'text': '객실 A · 총액 90,000원', 'truncated': False,
                    'elements': [{'ref': 'e1', 'tag': 'button', 'label': '결제하기'}]}
        agent.page = type('Page', (), {'evaluate': lambda *_args, **_options: observed})()
        clicks = []
        agent._click = lambda ref, _identity: clicks.append(ref)
        page = agent._read()
        action = {'snapshotId': page['snapshotId'], 'action': 'click', 'ref': 'e1'}
        approval = agent.act(action)
        observed['text'] = '객실 A · 총액 110,000원'
        with self.assertRaisesRegex(b.BrowserError, 'SNAPSHOT_STALE'):
            agent.act(action | {'approvalId': approval['approvalId']})
        self.assertEqual(clicks, [])
        self.assertIsNone(agent.pending)

        current = agent._read()
        action = action | {'snapshotId': current['snapshotId']}
        approval = agent.act(action)
        observed['elements'][0]['actionBinding'] = ['/different-checkout']
        with self.assertRaisesRegex(b.BrowserError, 'SNAPSHOT_STALE'):
            agent.act(action | {'approvalId': approval['approvalId']})
        self.assertEqual(clicks, [])

    def test_checkout_click_lost_readback_consumes_the_approval(self):
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        observed = {'url': 'https://example.org/checkout', 'title': 'Checkout', 'text': 'Total 90,000 won',
                    'truncated': False, 'elements': [{'ref': 'e1', 'tag': 'button', 'label': 'Pay'}]}
        agent.page = type('Page', (), {'evaluate': lambda *_args, **_options: observed})()
        clicks = []
        agent._click = lambda ref, _identity: clicks.append(ref)
        def fail_readback():
            raise b.BrowserError('PAGE_TIMEOUT', 504)
        agent._settle = fail_readback
        action = {'action': 'click', 'ref': 'e1', 'snapshotId': agent._read()['snapshotId']}
        approval = agent.act(action)
        approved = action | {'approvalId': approval['approvalId']}
        with self.assertRaisesRegex(b.BrowserError, 'ACTION_OUTCOME_UNKNOWN'):
            agent.act(approved)
        with self.assertRaisesRegex(b.BrowserError, 'SNAPSHOT_STALE'):
            agent.act(approved)
        self.assertEqual(clicks, ['e1'])

    def test_only_public_web_pages(self):
        for good in ('https://www.letskorail.com/', 'http://example.com/a?b=1', 'https://map.naver.com:443/p'):
            self.assertTrue(b.url_allowed(good), good)
        for bad in ('file:///C:/x', 'chrome://settings', 'javascript:alert(1)', 'data:text/html,x', 'https://localhost/',
                    'http://127.0.0.1/', 'http://192.168.0.1/', 'http://10.0.0.5/', 'http://100.75.229.95/', 'https://router.local/',
                    'https://user:pw@example.com/', 'https://example.com:8443/', 'http://intranet/', 'https://[::1]/', 'x' * 3000):
            self.assertFalse(b.url_allowed(bad), bad)

    def test_sensitive_fields_are_never_typed(self):
        for field in ({'type': 'password'}, {'autocomplete': 'cc-number'}, {'autocomplete': 'one-time-code'},
                      {'name': 'cardNo'}, {'label': '인증번호 6자리'}, {'placeholder': '비밀번호'}, {'id': 'cvc'}, {'label': '주민등록번호'}):
            self.assertTrue(b.sensitive_field(field), field)
        for field in ({'type': 'text', 'label': '출발역'}, {'type': 'search', 'placeholder': '검색어 입력'}, {'type': 'date', 'name': 'travelDate'}):
            self.assertFalse(b.sensitive_field(field), field)

    def test_irreversible_controls_need_approval(self):
        for control in ({'tag': 'button', 'label': '결제하기'}, {'tag': 'a', 'label': '예매'}, {'tag': 'button', 'label': '주문하기'},
                        {'tag': 'input', 'type': 'submit', 'label': 'Place order'}, {'tag': 'div', 'role': 'button', 'label': '예약 확정'},
                        {'tag': 'button', 'label': '보내기'}, {'tag': 'button', 'label': 'Delete'},
                        {'tag': 'button', 'type': 'submit', 'label': '등록'},
                        {'tag': 'button', 'label': '후기 등록'}, {'tag': 'button', 'label': '게시'},
                        {'tag': 'div', 'role': 'button', 'label': 'Publish review'}):
            self.assertTrue(b.risky_control(control), control)
        for control in ({'tag': 'button', 'label': '조회하기'}, {'tag': 'a', 'label': '다음 날짜'}, {'tag': 'button', 'label': '장바구니 보기'},
                        {'tag': 'input', 'type': 'text', 'label': '결제 금액 메모'}, {'tag': 'a', 'label': 'IANA-managed Reserved Domains'},
                        {'tag': 'a', 'label': 'Confirmation details'}, {'tag': 'a', 'label': 'Sender guide'},
                        {'tag': 'a', 'label': '후기 등록 내역'}, {'tag': 'button', 'label': '게시물 보기'}):
            self.assertFalse(b.risky_control(control), control)

    def test_typed_text_bounds(self):
        self.assertTrue(b.safe_text('서울'))
        self.assertTrue(b.safe_text('2026-11-20'))
        for bad in ('', 'x' * 501, '1234 5678 9012 3456', '110-123-456789', 'a\x00b', None):
            self.assertFalse(b.safe_text(bad), bad)

    def test_signature_changes_with_page(self):
        elements = [{'ref': 'e1', 'tag': 'button', 'type': '', 'label': '조회'}]
        same = b.signature('https://a.com/', elements)
        self.assertEqual(same, b.signature('https://a.com/', [dict(elements[0])]))
        self.assertNotEqual(same, b.signature('https://a.com/', [{'ref': 'e1', 'tag': 'button', 'type': '', 'label': '결제'}]))
        self.assertNotEqual(same, b.signature('https://b.com/', elements))


class DevToolsReceiveRecovery(unittest.TestCase):
    def test_read_timeout_keeps_partial_frame_and_skips_the_late_reply(self):
        from unittest.mock import Mock

        socket = b._Socket.__new__(b._Socket)
        socket.buffer = b''
        socket.message = bytearray()
        socket.sock = Mock()
        first = b'{"id":1,"result":{"value":"old"}}'
        second = b'{"id":2,"result":{"value":"ready"}}'
        socket.sock.recv.side_effect = [
            bytes([0x81, 126, 0]), TimeoutError(),
            bytes([len(first)]) + first + bytes([0x81, len(second)]) + second,
        ]
        page = b._Page.__new__(b._Page)
        page.next_id = 0
        page.ws = socket
        with self.assertRaisesRegex(b.BrowserError, 'DEVTOOLS_TIMEOUT'):
            page.call('Runtime.evaluate', {'expression': 'document.readyState'}, timeout=1)
        self.assertEqual(page.call('Runtime.evaluate', {'expression': 'document.readyState'}, timeout=1),
                         {'value': 'ready'})
        self.assertEqual(socket.buffer, b'')
        self.assertEqual(socket.sock.sendall.call_count, 2)

    def test_receive_preserves_a_message_split_between_frames_after_a_timeout(self):
        from unittest.mock import Mock

        socket = b._Socket.__new__(b._Socket)
        socket.buffer = b''
        socket.message = bytearray()
        socket.sock = Mock()
        socket.sock.recv.side_effect = [b'\x01\x03abc\x80', TimeoutError(), b'\x03def']
        with self.assertRaises(TimeoutError):
            socket.recv()
        self.assertEqual(socket.recv(), 'abcdef')
        self.assertEqual(socket.buffer, b'')

    def test_page_settling_rechecks_readiness_after_a_receive_timeout(self):
        from unittest.mock import Mock, patch

        agent = b.BrowserAgent(profile='unused')
        agent.page = Mock()
        agent.page.evaluate.side_effect = [b.BrowserError('DEVTOOLS_TIMEOUT', 504), 'complete']
        with patch.object(b.time, 'sleep'):
            agent._settle(timeout=5)
        self.assertEqual(agent.page.evaluate.call_count, 2)
        self.assertTrue(all(call.args == ('document.readyState',) and 0 < call.kwargs['timeout'] <= 5
                            for call in agent.page.evaluate.call_args_list))

class Shapes(unittest.TestCase):
    def test_failed_browser_handshake_releases_the_socket(self):
        for failure in (b'', b'HTTP/1.1 404 Not Found\r\n\r\n', TimeoutError()):
            with self.subTest(failure=failure), patch.object(b.socket, 'create_connection') as connect:
                sock = connect.return_value
                sock.recv.side_effect = [failure]
                with self.assertRaises((TimeoutError, b.BrowserError)):
                    b._Socket('ws://127.0.0.1:1234/page')
                sock.close.assert_called_once_with()

    def test_pc_media_observation_is_opt_in_and_never_reads_login(self):
        agent = b.BrowserAgent(profile='Z:/never-used')
        agent._ensure = lambda: None
        js = []
        agent.page = type('Page', (), {'evaluate': lambda self, expression, **kwargs:
            js.append(expression) or {'status': 'observed', 'positionMs': 4000}})()
        agent._read = lambda: {'loginRequired': True}
        self.assertEqual(agent.read({'observeMedia': True}), {'loginRequired': True})
        self.assertEqual(js, [])
        agent._read = lambda: {'snapshotId': 'pc-page'}
        self.assertEqual(agent.read({}), {'snapshotId': 'pc-page'})
        self.assertEqual(agent.read({'observeMedia': True})['media']['positionMs'], 4000)
        self.assertEqual(len(js), 1)
        for bad in ({'observeMedia': False}, {'observeMedia': True, 'script': 'x'}):
            with self.assertRaises(b.BrowserError):
                agent.read(bad)

    def test_public_read_uses_its_own_profile_and_returns_no_action_targets(self):
        owner_browser = b.BrowserAgent(profile='Z:/existing-profile')
        observed = {'url': 'https://example.com/', 'title': 'Public', 'text': 'Evidence',
                    'snapshotId': 'bound-to-pc', 'elements': [{'ref': 'e1'}]}

        def open_once(reader, request):
            self.assertNotEqual(owner_browser.profile, reader.profile)
            self.assertEqual(request, {'url': 'https://example.com/'})
            return observed

        with patch.object(b.BrowserAgent, 'open', open_once):
            self.assertEqual(owner_browser.public_read({'url': 'https://example.com/'}),
                             {'url': 'https://example.com/', 'title': 'Public', 'text': 'Evidence'})

    def test_empty_shell_is_not_evidence_and_anonymous_read_preserves_the_reason(self):
        agent = b.BrowserAgent(profile='unused')
        agent.page = type('Page', (), {'evaluate':lambda *_args, **_kwargs: {
            'url':'https://example.org/app','title':'App shell','text':'  ','elements':[]}})()
        expected = {'error':'PAGE_CONTENT_UNAVAILABLE','dataOnly':True}
        self.assertEqual(agent._read(), expected)
        self.assertIsNone(agent.snapshot)
        agent._settle = lambda: None
        self.assertEqual(agent._observe_action('click', {'ref': 'e1'}, {'label': 'Next'}, None, 'https://example.org/'),
                         {'error': 'ACTION_OUTCOME_UNKNOWN', 'navigationError': 'PAGE_CONTENT_UNAVAILABLE', 'dataOnly': True})
        with patch.object(b.BrowserAgent, 'open', return_value=expected):
            self.assertEqual(agent.public_read({'url':'https://example.org/app'}), expected)

    def test_anonymous_read_exports_only_matching_plain_navigation_candidates(self):
        agent = b.BrowserAgent(profile='unused')
        url = 'https://example.org/visitor'
        links = {
            'e1': 'https://example.org/access',
            'e2': 'https://example.org/access?token=fixture',
            'e3': 'https://elsewhere.example.org/access',
            'e4': 'https://example.org/visitor',
            'e5': 'https://example.org/visitor?menuId=accessibility&tab=2',
            'e6': 'https://example.org/visitor?tab=2&token=fixture',
            'e7': 'https://example.org/visitor?tab=1&tab=2',
            'e8': 'https://example.org/visitor?tab=%32',
            'e9': 'https://example.org/visitor?section=arbitrary-private-value',
        }

        def open_once(reader, request):
            reader.snapshot = {'url': url, 'plainLinkTargets': links,
                               'elements': {ref: {'label': 'Access guide'} for ref in links}}
            return {'url': url, 'text': 'Welcome', 'snapshotId': 'private-ref'}

        with patch.object(b.BrowserAgent, 'open', open_once):
            result = agent.public_read({'url': url})
        self.assertEqual(result, {'url': url, 'text': 'Welcome', 'navigationCandidates': [
            {'url': 'https://example.org/access', 'label': 'Access guide'},
            {'url': 'https://example.org/visitor?menuId=accessibility&tab=2', 'label': 'Access guide'}]})

    def test_seoul_access_redirect_is_not_a_reservation_page_or_login(self):
        path = '/management/ipRedirect.do'
        view = {'url': 'https://yeyak.seoul.go.kr' + path, 'title': 'Access notice',
                'text': 'Access notice', 'elements': [], 'truncated': False, 'httpStatus': 200}
        agent = b.BrowserAgent(profile='unused')
        with patch.object(agent, '_rendered_snapshot', return_value=view):
            agent.snapshot, agent.pending = {'id': 'old'}, object()
            self.assertEqual({'error': 'SEOUL_RESERVATION_ACCESS_REDIRECT', 'dataOnly': True}, agent._read())
            self.assertIsNone(agent.snapshot)
            self.assertIsNone(agent.pending)
            view['url'] = 'https://example.org' + path
            self.assertTrue(agent._read()['snapshotId'])

    def test_navigation_error_is_never_returned_as_page_evidence(self):
        agent = b.BrowserAgent(profile='Z:/never-used')
        agent._ensure = lambda: None
        agent.page = type('Page', (), {'call': lambda *args: {'errorText': 'net::ERR_CERT_AUTHORITY_INVALID'}})()
        with self.assertRaises(b.BrowserError) as error:
            agent.open({'url': 'https://example.com/'})
        self.assertEqual(error.exception.code, 'PAGE_NAVIGATION_FAILED')
        self.assertIsNone(agent.snapshot)

    def test_navigation_timeout_hides_the_previous_page_until_a_fresh_open(self):
        for failure in (TimeoutError(), b.BrowserError('DEVTOOLS_TIMEOUT', 504)):
            with self.subTest(failure=type(failure).__name__):
                agent = b.BrowserAgent(profile='unused')
                agent._ensure = lambda: None
                agent._settle = lambda: None
                agent.page = Mock()
                navigation = iter([failure, {}])
                def dispatch(method, *args):
                    if method == 'Page.getFrameTree':
                        return {}
                    result = next(navigation)
                    if isinstance(result, Exception):
                        raise result
                    return result
                agent.page.call.side_effect = dispatch
                agent.page.evaluate.return_value = {
                    'url': 'https://example.com/fresh', 'title': 'Fresh', 'text': 'New page',
                    'elements': [], 'truncated': False,
                }
                agent.snapshot = {'id': 'old'}
                old_result = {'error': 'PAGE_TIMEOUT', 'dataOnly': True}
                self.assertEqual(agent.open({'url': 'https://example.com/slow'}), old_result)
                self.assertEqual(agent.read({}), old_result)
                agent.page.evaluate.assert_not_called()
                self.assertIsNone(agent.snapshot)
                with self.assertRaisesRegex(b.BrowserError, 'OWNER_LOGIN_PAGE_CHANGED'):
                    agent.owner_login_form({'origin': 'https://example.com'})
                fresh = agent.open({'url': 'https://example.com/fresh'})
                self.assertEqual(fresh['text'], 'New page')
                self.assertTrue(fresh['snapshotId'])

    @patch.object(b.time, "sleep")
    def test_late_cross_service_navigation_recovers_only_the_requested_document_without_reopening(self, _sleep):
        agent = b.BrowserAgent(profile='unused')
        agent._ensure = lambda: None
        agent.page = Mock()
        target = 'https://example.org/courses?year=2027'
        frame = {'id': 'tab', 'loaderId': 'old', 'url': target}
        history = {'url': 'https://example.org/member/#courses', 'userTypedURL': target}
        navigations = []
        def dispatch(method, *args):
            if method == 'Page.getFrameTree':
                return {'frameTree': {'frame': frame.copy()}}
            if method == 'Page.getNavigationHistory':
                return {'currentIndex': 0, 'entries': [history.copy()]}
            self.assertEqual(method, 'Page.navigate')
            navigations.append(args[0]['url'])
            raise TimeoutError()
        agent.page.call.side_effect = dispatch
        self.assertEqual('PAGE_TIMEOUT', agent.open({'url': target})['error'])
        frame.update(loaderId='new', url='https://another.example.org/member/')
        self.assertEqual('PAGE_TIMEOUT', agent.read({})['error'])
        frame.update(url='https://example.org/member/', urlFragment='#courses', unreachableUrl=target)
        self.assertEqual('PAGE_TIMEOUT', agent.read({})['error'])
        frame.pop('unreachableUrl')
        history['userTypedURL'] = 'https://example.org/other'
        self.assertEqual('PAGE_TIMEOUT', agent.read({})['error'])
        agent.page.evaluate.assert_not_called()
        history['userTypedURL'] = target
        agent.page.evaluate.return_value = {
            'url': history['url'], 'text': 'Welcome', 'title': 'Account', 'elements': [], 'truncated': False,
        }
        self.assertTrue(agent.read({})['snapshotId'])
        self.assertEqual([target], navigations)

    def test_current_page_read_waits_for_the_original_navigation_to_commit(self):
        agent = b.BrowserAgent(profile="unused")
        agent._ensure = lambda: None
        agent.page = Mock()
        target = "https://example.org/lookup"
        frame = {"id": "main", "loaderId": "old", "url": "about:blank"}
        navigations = []

        def dispatch(method, arguments, *timeout):
            if method == "Page.getFrameTree":
                return {"frameTree": {"frame": frame.copy()}}
            self.assertEqual("Page.navigate", method)
            navigations.append(arguments["url"])
            raise TimeoutError()

        agent.page.call.side_effect = dispatch
        agent.page.evaluate.return_value = {
            "url": target, "text": "Ready for lookup", "title": "Lookup", "elements": [], "truncated": False,
        }
        self.assertEqual("PAGE_TIMEOUT", agent.open({"url": target})["error"])
        agent.page.evaluate.assert_not_called()
        with patch.object(b.time, "sleep", side_effect=lambda _: frame.update(loaderId="new", url=target)) as wait:
            self.assertTrue(agent.read({})["snapshotId"])
        wait.assert_called_once_with(0.25)
        self.assertEqual([target], navigations)

    def test_navigation_acknowledgment_cannot_expose_previous_document(self):
        agent = b.BrowserAgent(profile="unused")
        agent._ensure = lambda: None
        agent._settle = lambda: None
        agent.page = Mock()
        old_url = "https://example.org/previous"
        entry = "https://forms.gle/form_fixture"
        destination = "https://docs.google.com/forms/d/e/form_fixture/viewform"
        frame = {"id": "main", "loaderId": "old", "url": old_url}
        agent.page.evaluate.return_value = {
            "url": old_url, "text": "Previous service", "title": "Previous", "elements": [], "truncated": False,
        }

        def dispatch(method, arguments, *timeout):
            if method == "Page.getFrameTree":
                return {"frameTree": {"frame": frame.copy()}}
            self.assertEqual("Page.navigate", method)
            self.assertEqual(entry, arguments["url"])
            return {"frameId": "main", "loaderId": "expected"}

        agent.page.call.side_effect = dispatch
        self.assertEqual({"error": "PAGE_TIMEOUT", "dataOnly": True}, agent.open({"url": entry}))
        agent.page.evaluate.assert_not_called()

        with patch.object(b.time, "sleep"):
            frame.update(loaderId="unrelated", url="https://docs.google.com/forms/d/e/other/viewform")
            self.assertEqual("PAGE_TIMEOUT", agent.read({})["error"])
            agent.page.evaluate.assert_not_called()

        frame.update(loaderId="expected", url=destination)
        agent.page.evaluate.return_value = {
            "url": destination, "text": "Fixture questionnaire", "title": "Survey", "elements": [], "truncated": False,
        }
        self.assertEqual(destination, agent.read({})["url"])
        self.assertEqual(1, sum(step.args[0] == "Page.navigate" for step in agent.page.call.call_args_list))

    def test_timeout_after_dispatch_does_not_mark_the_click_safe_to_repeat(self):
        agent = b.BrowserAgent(profile='unused')
        agent._settle = lambda: None
        agent._read = Mock(side_effect=TimeoutError())
        agent.snapshot = {'id': 'before'}
        agent.pending = {'id': 'before'}
        result = agent._observe_action('click', {'ref': 'e1'}, {'label': 'Next'}, None, 'https://example.org/')
        self.assertEqual(result, {'error': 'ACTION_OUTCOME_UNKNOWN', 'navigationError': 'PAGE_TIMEOUT', 'dataOnly': True})
        self.assertIsNone(agent.snapshot)
        self.assertIsNone(agent.pending)

    def test_login_snapshot_returns_no_credentials_or_navigation_targets(self):
        agent = b.BrowserAgent(profile='Z:/never-used')
        agent.page = type('Page', (), {'evaluate': lambda *args, **kwargs: {
            'url': 'https://example.com/login?state=opaque', 'text': 'private view',
            'elements': [{'editable': True, 'autocomplete': 'one-time-code'}],
        }})()
        self.assertEqual(agent._read(), {'loginRequired': True, 'dataOnly': True})
        self.assertIsNone(agent.snapshot)

    def test_public_read_rejects_urls_with_authentication_state(self):
        agent = b.BrowserAgent(profile='Z:/never-used')
        for url in ('http://example.com/', 'https://example.com/?state=opaque', 'https://example.com/#code'):
            with self.assertRaises(b.BrowserError) as error:
                agent.public_read({'url': url})
            self.assertEqual(error.exception.code, 'URL_NOT_ALLOWED')

    def test_bad_requests_are_rejected_before_touching_a_browser(self):
        agent = b.BrowserAgent(profile='Z:/never-used', chrome='Z:/missing.exe')
        with self.assertRaises(b.BrowserError) as e: agent.open({'url': 'http://127.0.0.1/'})
        self.assertEqual(e.exception.code, 'URL_NOT_ALLOWED')
        with self.assertRaises(b.BrowserError) as e: agent.open({'url': 'https://example.com', 'extra': 1})
        self.assertEqual(e.exception.code, 'URL_NOT_ALLOWED')
        with self.assertRaises(b.BrowserError) as e: agent.act({'snapshotId': 'x', 'action': 'run_js'})
        self.assertEqual(e.exception.code, 'ACTION_UNKNOWN')
        with self.assertRaises(b.BrowserError) as e: agent.act({'snapshotId': 'x', 'action': 'click', 'script': '1'})
        self.assertEqual(e.exception.code, 'ACT_SHAPE')


if __name__ == '__main__':
    unittest.main()
