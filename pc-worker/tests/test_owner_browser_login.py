"""Exercise the actual owner-input CDP code using locally fulfilled HTTPS pages."""
import json
import re
import sys
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'deployed'))
import browser_agent as browser


def attach_test_chromium(playwright, agent):
    # _ensure already attached the worker to this isolated instance. Read its
    # browser socket directly instead of starting another HTTP readiness probe.
    lines = (agent.profile / 'DevToolsActivePort').read_text(encoding='ascii').splitlines()
    if len(lines) < 2:
        raise AssertionError('Isolated Chromium did not publish its browser socket')
    port, endpoint = lines[:2]
    if (not re.fullmatch(r'[0-9]{1,5}', port) or not 1 <= int(port) <= 65535
            or not re.fullmatch(r'/devtools/browser/[0-9a-f-]+', endpoint)):
        raise AssertionError('Isolated Chromium published a malformed browser socket')
    return playwright.chromium.connect_over_cdp(f'ws://127.0.0.1:{port}{endpoint}', timeout=10_000)


def wait_for_worker(future, page):
    # Playwright dispatches the synthetic site's network events on this thread.
    deadline = time.monotonic() + 60
    while not future.done() and time.monotonic() < deadline:
        page.wait_for_timeout(100)
    return future.result(timeout=0)


class OwnerLoginDialog(unittest.TestCase):
    def test_acastar_classroom_retries_only_unreadable_landing_and_preserves_handover(self):
        from unittest.mock import Mock, call, patch
        agent = browser.BrowserAgent(profile='unused')
        agent.page = Mock()
        agent.page.call.return_value = {'frameTree': {'frame': {'id': 'classroom'}}}
        home = call(browser.ACASTAR_HOME)
        login = call(browser.ACASTAR_ORIGIN + '/Member/Login/')
        study = call(browser.ACASTAR_STUDY)
        secure = {'loginRequired': True, 'loginOrigin': browser.ACASTAR_ORIGIN}
        handover = {'loginRequired': True}
        unavailable = {'error': 'PAGE_CONTENT_UNAVAILABLE'}
        signed_in = {'snapshotId': 'current', 'url': browser.ACASTAR_HOME}
        courses = {'snapshotId': 'courses', 'url': browser.ACASTAR_STUDY}
        cases = [
            ([unavailable, secure], [home, login], secure),
            ([TimeoutError(), handover], [home, login], handover),
            ([handover], [home], handover),
            ([unavailable, unavailable], [home, login], unavailable),
            ([signed_in, courses], [home, study], courses),
        ]
        for observations, visits, expected in cases:
            with self.subTest(visits=visits), patch.object(agent, '_ensure'), \
                    patch.object(agent, '_navigate_to', side_effect=observations) as navigate:
                self.assertEqual(agent.open({'url': browser.ACASTAR_STUDY}), expected)
                self.assertEqual(navigate.call_args_list, visits)
                self.assertEqual(agent.owner_login_return_url, browser.ACASTAR_STUDY)

    def test_owner_login_observation_requires_bound_attempt_and_positive_marker(self):
        from unittest.mock import Mock, patch
        agent = browser.BrowserAgent(profile='unused')
        agent.page = Mock()
        origin = browser.KAIRB_ORIGIN
        request = {'origin': origin}
        with patch.object(browser.time, 'monotonic', return_value=1000):
            self.assertEqual(agent.owner_login_observe(request), {'signedIn': False, 'origin': origin})
            agent.page.evaluate.assert_called_once_with('1', timeout=4)
            agent.owner_login_attempt = ('0' * 64, 1100, agent.page, origin, None)
            agent.page.evaluate.side_effect = [1, origin, False, False]
            self.assertFalse(agent.owner_login_observe(request)['signedIn'])
            agent.page.evaluate.side_effect = [1, origin, False, True]
            self.assertTrue(agent.owner_login_observe(request)['signedIn'])
            agent.page.evaluate.side_effect = [1]
            self.assertFalse(agent.owner_login_observe({'origin': 'https://example.org'})['signedIn'])
            agent.owner_login_attempt = None
            agent.restored_owner_session = (agent.page, origin)
            agent.work_origin = origin
            agent.page.evaluate.side_effect = [1, origin, False, False]
            self.assertFalse(agent.owner_login_observe(request)['signedIn'])
            agent.page.evaluate.side_effect = [1, origin, False, True]
            self.assertTrue(agent.owner_login_observe(request)['signedIn'])

    def test_owner_login_observation_distinguishes_a_closed_page_from_a_timeout(self):
        from unittest.mock import Mock
        agent = browser.BrowserAgent(profile='unused')
        page = agent.page = Mock()
        request = {'origin': browser.KAIRB_ORIGIN}
        page.evaluate.side_effect = browser.BrowserError('DEVTOOLS_TIMEOUT', 504)
        with self.assertRaises(browser.BrowserError) as timeout:
            agent.owner_login_observe(request)
        self.assertEqual(timeout.exception.code, 'DEVTOOLS_TIMEOUT')
        self.assertIs(agent.page, page)
        page.evaluate.side_effect = browser.BrowserError('DEVTOOLS_CLOSED', 502)
        with self.assertRaises(browser.BrowserError) as closed:
            agent.owner_login_observe(request)
        self.assertEqual(closed.exception.code, 'BROWSER_WORK_PAGE_GONE')
        self.assertIsNone(agent.page)
        agent.page = page
        agent.restored_owner_session = (page, request['origin'])
        agent.work_origin = request['origin']
        page.evaluate.side_effect = [1, browser.BrowserError('DEVTOOLS_CLOSED', 502)]
        with self.assertRaises(browser.BrowserError) as closed_during_read:
            agent.owner_login_observe(request)
        self.assertEqual(closed_during_read.exception.code, 'BROWSER_WORK_PAGE_GONE')
        self.assertIsNone(agent.page)

    def test_cooldown_reports_remaining_time_without_using_the_form(self):
        from unittest.mock import patch
        agent = browser.BrowserAgent(profile='unused')
        agent.page = object()
        challenge = '0' * 64
        agent.owner_login = (challenge, 2000, agent.page, 1, 'form')
        agent.owner_login_attempts = [950, 965, 985]
        with patch.object(browser.time, 'monotonic', return_value=1000):
            result = agent.owner_login_submit({'challenge':challenge,'account':'fixture','password':'fixture'})
        self.assertEqual(result, {'signedIn':False,'outcome':'retry_later','retryAfterSeconds':250})
        self.assertEqual(len(agent.owner_login_attempts), 3)

    def test_only_login_response_alert_is_dismissed(self):
        def event(kind, url):
            return {'method': 'Page.javascriptDialogOpening', 'params': {
                'type':kind, 'url':url, 'message':'비밀번호가 일치하지 않습니다 [private fixture]'}}
        origin = 'https://www.kairb.org/member/login_reg.php'
        messages = iter([event('confirm', origin), event('alert', 'https://example.org/'),
                         event('alert', origin), {'id': 1, 'result': {'value': True}}])
        class Wire:
            sent = []
            sock = type('Socket', (), {'settimeout': lambda self, timeout: None})()
            def send(self, data):
                self.sent.append(json.loads(data))
            def recv(self):
                return json.dumps(next(messages))
        page = browser._Page.__new__(browser._Page)
        page.ws = Wire()
        page.next_id = 0
        page.owner_login_dialogs = 0
        self.assertEqual(page.call('Runtime.evaluate'), {'value':True})
        self.assertEqual(page.owner_login_dialogs, 1)
        self.assertEqual(page.owner_login_notice, 'correct_input')
        self.assertEqual([r['method'] for r in page.ws.sent], ['Runtime.evaluate', 'Page.handleJavaScriptDialog'])

try:
    from playwright.sync_api import sync_playwright
except ImportError:
    sync_playwright = None


@unittest.skipUnless(sync_playwright and any(Path(p).is_file() for p in browser.CHROME_CANDIDATES),
                     'Headless browser fixture requires Playwright and installed Chrome')
class OwnerLogin(unittest.TestCase):
    def test_late_form_and_click_result_are_read_without_repeating_the_action(self):
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch

        url = 'https://example.org/delayed-form'
        agent = browser.BrowserAgent()
        self.addCleanup(agent.dispose)
        agent._ensure()
        with sync_playwright() as pw:
            chrome = attach_test_chromium(pw, agent)
            context = chrome.contexts[0]
            context.route(url, lambda route: route.fulfill(content_type='text/html', body='<body></body>'))
            def exercise():
                evaluate = agent.page.evaluate
                observations = []
                def observe(script, **kwargs):
                    result = evaluate(script, **kwargs)
                    if script == browser.SNAPSHOT_JS and not result.get('elements') and not result.get('text'):
                        observations.append(True)
                        # Hydration starts only after the worker really observed the empty document.
                        if len(observations) == 1:
                            evaluate("""setTimeout(() => {
                              const b = document.createElement('button');
                              b.textContent = 'Next';
                              b.onclick = () => { window.clicks = (window.clicks || 0) + 1; b.remove(); };
                              document.body.append(b);
                            }, 180)""")
                        elif len(observations) == 2:
                            evaluate("setTimeout(() => document.body.textContent = 'Details loaded', 180)")
                    return result
                with patch.object(agent.page, 'evaluate', observe):
                    initial = agent.open({'url': url})
                    self.assertIn('Next', initial.get('text', ''))
                    outcome = agent.act(dict(snapshotId=initial['snapshotId'], action='click', ref=initial['elements'][0]['ref']))
                    self.assertIn('Details loaded', outcome.get('text', ''))
                    self.assertEqual(1, evaluate('window.clicks'))
                    self.assertEqual(2, len(observations))
            with ThreadPoolExecutor(max_workers=1) as worker:
                wait_for_worker(worker.submit(exercise), context.pages[0])

    def test_delayed_observation_preserves_auth_and_document_boundaries(self):
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch

        url = 'https://example.org/delayed'
        agent = browser.BrowserAgent()
        self.addCleanup(agent.dispose)
        agent._ensure()
        with sync_playwright() as pw:
            chrome = attach_test_chromium(pw, agent)
            context = chrome.contexts[0]
            context.route(url, lambda route: route.fulfill(content_type='text/html', body='<body></body>'))
            def exercise():
                evaluate = agent.page.evaluate
                for mode, change in [
                    ('blank', ''),
                    ('auth', "document.body.innerHTML = '<input type=password>private test notice'"),
                    ('changed_url', "history.pushState({}, '', '/different'); document.body.textContent = 'Unrelated'"),
                    ('new_document', "location.reload()"),
                ]:
                    with self.subTest(mode=mode):
                        def observe(script, **kwargs):
                            result = evaluate(script, **kwargs)
                            if script == browser.SNAPSHOT_JS:
                                evaluate('setTimeout(() => {' + change + '}, 20)')
                            return result
                        with patch.object(agent.page, 'evaluate', observe):
                            page = agent.open({'url': url})
                        if mode == 'auth':
                            self.assertTrue(page.get('loginRequired'))
                            self.assertNotIn('text', page)
                        else:
                            self.assertEqual('PAGE_CONTENT_UNAVAILABLE', page.get('error'))
                        self.assertNotIn('snapshotId', page)
            with ThreadPoolExecutor(max_workers=1) as worker:
                wait_for_worker(worker.submit(exercise), context.pages[0])

    def test_lost_navigation_reply_on_switching_services_does_not_require_a_second_visit(self):
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch

        first_url = 'https://example.org/booking'
        second_url = 'https://example.net/account'
        visits = []
        agent = browser.BrowserAgent()
        self.addCleanup(agent.dispose)
        agent._ensure()
        with sync_playwright() as pw:
            chrome = attach_test_chromium(pw, agent)
            context = chrome.contexts[0]
            def serve(route):
                if route.request.url not in (first_url, second_url):
                    return route.abort()
                visits.append(route.request.url)
                route.fulfill(content_type='text/html', body='<main>'+('Source' if route.request.url == first_url else 'Destination')+'</main>')
            context.route('**/*', serve)
            def switch():
                self.assertIn('Source', agent.open({'url': first_url})['text'])
                call = agent.page.call
                def lose_reply(method, *args, **kwargs):
                    response = call(method, *args, **kwargs)
                    if method == 'Page.navigate':
                        raise TimeoutError()
                    return response
                with patch.object(agent.page, 'call', lose_reply):
                    agent.open({'url': second_url})
                    observed = agent.read({})
                self.assertEqual(second_url, observed['url'])
                self.assertIn('Destination', observed['text'])
                self.assertNotIn('Source', observed['text'])
            with ThreadPoolExecutor(max_workers=1) as worker:
                wait_for_worker(worker.submit(switch), context.pages[0])
            self.assertEqual(visits, [first_url, second_url])

    def test_respondent_sections_radio_groups_and_single_reviewed_submission(self):
        from concurrent.futures import ThreadPoolExecutor

        base = 'https://docs.google.com/forms/d/e/synthetic/'
        intro = ('<form action="formResponse"><input type="hidden" name="pageHistory" value="0">'
                 '<button type="button" role="button" jsname="OCpkoe" onclick="location.href=this.form.action">Next</button></form>')
        group = ('<section role="radiogroup" aria-label="{}"><button type="button" role="radio" '
                 'aria-checked="false" onclick="this.setAttribute(\'aria-checked\',\'true\')">Same option</button></section>')
        form = ('<form action="formResponse" method="post"><input type="hidden" name="pageHistory" value="0,1">'
                + group.format('First question') + group.format('Second question') + '<textarea aria-label="Comment"></textarea><button>Submit</button></form>')
        posts = []
        agent = browser.BrowserAgent()
        self.addCleanup(agent.dispose)
        agent._ensure()
        with sync_playwright() as pw:
            chrome = attach_test_chromium(pw, agent)
            context = chrome.contexts[0]
            def serve(route):
                if route.request.url not in (base + 'viewform', base + 'formResponse'):
                    return route.abort()
                if route.request.method == 'POST':
                    posts.append(True)
                    body = '<main>Response recorded</main>'
                else:
                    body = intro if route.request.url.endswith('viewform') else form
                route.fulfill(content_type='text/html', body=body)
            context.route('**/*', serve)
            def click(page, item, **extra):
                return agent.act(dict(snapshotId=page['snapshotId'], ref=item['ref'], action='click', **extra))
            def run():
                first = agent.open({'url': base + 'viewform'})
                second = click(first, first['elements'][0])
                self.assertEqual(second['formDraftReadback'], 'section')
                radios = [e for e in second['elements'] if e['role'] == 'radio']
                self.assertEqual([e['groupLabel'] for e in radios], ['First question', 'Second question'])
                self.assertTrue(all(not e['checked'] for e in radios))
                updated = click(second, radios[1])
                self.assertEqual(updated['formDraftReadback'], 'choice')
                self.assertEqual([e['checked'] for e in updated['elements'] if e['role'] == 'radio'], [False, True])
                with self.assertRaisesRegex(browser.BrowserError, 'SNAPSHOT_STALE'):
                    click(second, radios[0])
                field = next(e for e in updated['elements'] if e['label'] == 'Comment')
                updated = agent.act({'action': 'type', 'text': 'Helpful', 'ref': field['ref'], 'snapshotId': updated['snapshotId']})
                self.assertEqual(updated.get('formDraftReadback'), 'field')
                self.assertIs(updated['performed']['valueVerified'], True)
                final = next(e for e in updated['elements'] if e['label'] == 'Submit')
                review = click(updated, final)
                self.assertEqual(review['status'], 'approval_required')
                self.assertFalse(posts)
                receipt = click(updated, final, approvalId=review['approvalId'])
                self.assertIn('Response recorded', receipt['text'])
                self.assertNotIn('formDraftReadback', receipt)
                with self.assertRaisesRegex(browser.BrowserError, 'SNAPSHOT_STALE'):
                    click(updated, final, approvalId=review['approvalId'])
            with ThreadPoolExecutor(max_workers=1) as executor:
                wait_for_worker(executor.submit(run), context.pages[0])
            self.assertEqual(posts, [True])

    def test_acastar_frameset_login_returns_to_courses_and_never_repeats_the_post(self):
        from concurrent.futures import ThreadPoolExecutor
        from urllib.parse import parse_qs

        origin = browser.ACASTAR_ORIGIN
        form = ('<form id="form" name="form" method="post" action="/Member/Login/process.asp">'
                '<input type="text" name="id" id="id_req"><input type="password" name="passwd" id="right_passwd_req">'
                '<input type="button" onclick="login()"></form>')
        shell = '<frameset rows="*,0"><frame src="/companys/hallym/"></frameset>'
        courses = '<a href="/Member/Logout/">로그아웃</a><a href="/course/1">내 강의실</a>'
        posts = []
        classroom_visits = []
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                def serve(route):
                    req = route.request
                    if req.url == browser.ACASTAR_STUDY:
                        classroom_visits.append(bool(posts))
                    if req.method == 'POST':
                        self.assertEqual(req.url, browser.ACASTAR_POST)
                        posts.append(parse_qs(req.post_data))
                        route.fulfill(status=303, headers={'Location': origin + '/'}, body='')
                    elif req.url == browser.ACASTAR_STUDY and not posts:
                        route.fulfill(content_type='text/html; charset=utf-8', body=
                                      '<script>alert("로그인 정보가 없습니다.\\n다시 로그인 해주세요.");top.location="/";</script>')
                    else:
                        body = shell if req.url == origin + '/' else courses if posts else form
                        route.fulfill(content_type='text/html; charset=utf-8', body=body)
                context.route('**/*', serve)

                def run():
                    self.assertEqual(agent.open({'url': origin}), {
                        'loginRequired': True, 'dataOnly': True, 'loginOrigin': origin})
                    challenge = agent.owner_login_form({'origin': origin})['challenge']
                    args = {'challenge': challenge, 'account': 'fixture-id', 'password': 'fixture-password'}
                    agent.page.evaluate("document.querySelector('form').action = '/different/'")
                    with self.assertRaisesRegex(browser.BrowserError, 'OWNER_LOGIN_FORM_CHANGED'):
                        agent.owner_login_submit(args)
                    self.assertFalse(posts)
                    self.assertEqual(agent.open({'url': browser.ACASTAR_STUDY})['loginOrigin'], origin)
                    self.assertEqual(classroom_visits, [])
                    args['challenge'] = agent.owner_login_form({'origin': origin})['challenge']
                    self.assertTrue(agent.owner_login_submit(args)['signedIn'])
                    self.assertTrue(agent.owner_login_status({'challenge': args['challenge']})['signedIn'])
                    self.assertTrue(agent.owner_login_observe({'origin': origin})['signedIn'])
                    observed = agent.read({})
                    self.assertEqual(observed['url'], browser.ACASTAR_STUDY)
                    self.assertIn('내 강의실', observed['text'])
                    with self.assertRaisesRegex(browser.BrowserError, 'OWNER_LOGIN_EXPIRED'):
                        agent.owner_login_submit(args)
                    self.assertEqual(agent.open({'url': browser.ACASTAR_STUDY})['url'], browser.ACASTAR_STUDY)
                    self.assertEqual(classroom_visits, [True, True])

                with ThreadPoolExecutor(max_workers=1) as executor:
                    wait_for_worker(executor.submit(run), context.pages[0])
                self.assertEqual(posts, [{'id': ['fixture-id'], 'passwd': ['fixture-password']}])
        finally:
            agent.dispose()

    def test_image_link_follows_its_same_origin_popup(self):
        for timeout_on in (1, 2):
            with self.subTest(timeout_on=timeout_on):
                self._exercise_same_origin_popup(timeout_on)

    def _exercise_same_origin_popup(self, timeout_on):
        from concurrent.futures import ThreadPoolExecutor
        from unittest.mock import patch

        origin = 'https://example.org'
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                context.route(origin + '/**', lambda route: route.fulfill(
                    content_type='text/html; charset=utf-8',
                    body=('<video controls></video>' if route.request.url.endswith('/player')
                          else '<a href="/player" target="_blank" rel="opener"><img alt="수강하기" width="36" height="36"></a>')))
                def open_popup():
                    opened = agent.open({'url': origin + '/'})
                    control = next(e for e in opened['elements'] if e['label'] == '수강하기')
                    original_call = agent.page.call
                    target_reads = 0

                    def page_call(method, *args, **kwargs):
                        nonlocal target_reads
                        if method == 'Target.getTargets':
                            target_reads += 1
                            if target_reads == timeout_on:
                                raise browser.BrowserError('DEVTOOLS_TIMEOUT', 504)
                        return original_call(method, *args, **kwargs)

                    # Fail either side of the click while the socket still works
                    # and the test browser's HTTP check is unavailable.
                    with patch.object(agent, '_port', return_value=None), patch.object(agent.page, 'call', page_call), \
                            patch.object(agent, '_click', wraps=agent._click) as click:
                        result = agent.act({'snapshotId':opened['snapshotId'],'ref':control['ref'],'action':'click'})
                    return result, target_reads, click.call_count
                with ThreadPoolExecutor(max_workers=1) as executor:
                    future = executor.submit(open_popup)
                    result, target_reads, clicks = wait_for_worker(future, context.pages[0])
                self.assertEqual(result['url'], origin + '/player')
                self.assertEqual(target_reads, 3)
                self.assertEqual(clicks, 1)
                self.assertIn('동영상 재생', [e['label'] for e in result['elements']])
        finally:
            agent.dispose()
    def test_completed_course_proof_requires_a_visible_row_on_the_official_list(self):
        from concurrent.futures import ThreadPoolExecutor
        origin = 'https://www.kairb.org'
        rows = """<table class="bbs">
          <tr><th>번호</th><th>강의 제목</th><th>이수 교시</th><th>재수강</th></tr>
          <tr><td>1</td><td>Verified Fixture</td><td>3교시</td><td></td></tr>
          <tr hidden><td>2</td><td>Hidden Fixture</td><td>3</td><td></td></tr>
          <tr><td>3</td><td>Pending Fixture</td><td>0</td><td></td></tr>
          <tr><td>4</td><td>Named Lesson Fixture</td><td>[7교시] 합성 차시</td><td><button>다시보기 &gt;</button></td></tr>
          <tr><td>5</td><td>Unverified Fixture</td><td>[9교시] 합성 차시</td><td><button>수강 신청</button></td></tr>
          <tr><td>6</td><td>Hidden Replay Fixture</td><td>[3교시] 합성 차시</td><td><button hidden>다시보기</button></td></tr>
        </table>"""
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                context.route(origin + '/**', lambda route: route.fulfill(
                    content_type='text/html; charset=utf-8', body=rows))

                def observe():
                    agent.open({'url': browser.KAIRB_COMPLETED})
                    official = agent.read({})
                    agent.open({'url': origin + '/faq/'})
                    return official, agent.read({})

                with ThreadPoolExecutor(max_workers=1) as executor:
                    future = executor.submit(observe)
                    official, unrelated = wait_for_worker(future, context.pages[0])
                self.assertEqual(official['completedCourseTitles'], ['Verified Fixture', 'Named Lesson Fixture'])
                self.assertNotIn('completedCourseTitles', unrelated)
        finally:
            agent.dispose()

    def test_pc_pdf_reads_only_a_same_session_observed_document(self):
        from concurrent.futures import ThreadPoolExecutor
        origin = 'https://example.org'
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                def route(request):
                    if request.request.url.endswith('/receipt.pdf'):
                        request.fulfill(content_type='application/pdf', body='%PDF-1.7 fixture')
                    else:
                        request.fulfill(content_type='text/html', body=
                            '<a href="/receipt.pdf">Receipt</a><a href="https://invalid.example/receipt.pdf">External</a>')
                context.route(origin+'/**',route)

                def observe():
                    observed=agent.open({'url':origin+'/'})
                    eligible=[item for item in observed['elements'] if item.get('sameSessionPdf')]
                    self.assertEqual([item['label'] for item in eligible],['Receipt'])
                    selection = {'snapshotId': observed['snapshotId'], 'ref': eligible[0]['ref']}
                    result = agent.save_pdf(selection)
                    agent.page.evaluate("document.querySelector('a').href = '/new-receipt.pdf'")
                    with self.assertRaises(browser.BrowserError) as changed:
                        agent.save_pdf(selection)
                    self.assertEqual(str(changed.exception), 'SNAPSHOT_STALE')
                    return result

                with ThreadPoolExecutor(max_workers=1) as executor:
                    task=executor.submit(observe)
                    result=wait_for_worker(task, context.pages[0])
                self.assertEqual(browser.base64.b64decode(result['pdfBase64']), b'%PDF-1.7 fixture')
                self.assertEqual(result['sourceSha256'], browser.hashlib.sha256((origin+'/receipt.pdf').encode()).hexdigest())
        finally:
            agent.dispose()

    def test_owner_login_reopens_the_canonical_form_from_the_site_home(self):
        from concurrent.futures import ThreadPoolExecutor
        origin = 'https://www.kairb.org'
        home = 'https://kairb.org/'
        login_path = origin + '/member/'
        form = ('<form method="post" action="/member/login_reg.php"><input name="id">'
                '<input type="password" name="passwd"><input type="submit"></form>')
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                context.route(home, lambda route: route.fulfill(
                    content_type='text/html', body='<input type="password">'))
                context.route(login_path, lambda route: route.fulfill(content_type='text/html', body=form))
                def observe():
                    initial = agent.open({'url': home})
                    self.assertEqual(initial.get('loginOrigin'), origin)
                    return agent.owner_login_form({'origin': origin})
                with ThreadPoolExecutor(max_workers=1) as executor:
                    task = executor.submit(observe)
                    result = wait_for_worker(task, context.pages[0])
                self.assertEqual(result.get('origin'), origin)
                self.assertRegex(result['challenge'], r'^[a-f0-9]{64}$')
                self.assertEqual(context.pages[0].url, login_path)
        finally:
            agent.dispose()

    def test_worker_reads_through_the_result_alert(self):
        origin = 'https://www.kairb.org'
        agent = browser.BrowserAgent()
        try:
            agent._ensure()
            with sync_playwright() as pw:
                chrome = attach_test_chromium(pw, agent)
                context = chrome.contexts[0]
                def route(request):
                    path = request.request.url.removeprefix(origin)
                    if request.request.method == 'POST':
                        response = '<script>alert("fixture response");location.replace("/");</script>'
                    elif path == '/':
                        response = '<p>Landing page without logout control</p>'
                    elif path == '/cme/cme_ing.php':
                        response = '<h1>나의 교육수강</h1><button>수강하기</button>'
                    else:
                        response = '<form method="post" action="/member/login_reg.php"><input name="id"><input type="password" name="passwd"><input type="submit"></form>'
                    request.fulfill(content_type='text/html; charset=utf-8', body=response)
                context.route('https://www.kairb.org/**', route)
                # Let Playwright serve routed requests while the actual worker waits in CDP.
                from concurrent.futures import ThreadPoolExecutor
                def login():
                    agent.open({'url':origin+'/member/'})
                    challenge = agent.owner_login_form({'origin':origin})['challenge']
                    return agent.owner_login_submit({'challenge':challenge, 'account':'fixture', 'password':'fixture'})
                with ThreadPoolExecutor(max_workers=1) as executor:
                    future = executor.submit(login)
                    self.assertEqual(wait_for_worker(future, context.pages[0]), {'signedIn': True, 'outcome': 'signed_in'})
        finally:
            agent.dispose()

    def test_exact_form_one_use_and_real_signed_in_marker(self):
        origin = 'https://www.kairb.org'
        form_html = '<form name="loginF" method="post" action="/member/login_reg.php"><input name="id"><input type="password" name="passwd"><input type="submit"></form>'
        submitted = []
        with sync_playwright() as pw:
            chrome = pw.chromium.launch(executable_path=next(p for p in browser.CHROME_CANDIDATES if Path(p).is_file()),headless=True)
            context = chrome.new_context()
            page = context.new_page()
            def route(request):
                if request.request.method == 'POST':
                    submitted.append(request.request.post_data)
                    body = '<a href="/member/logout.php">Logout</a>'
                else:
                    body = form_html
                request.fulfill(content_type='text/html; charset=utf-8', body=body)
            context.route('**/*', route)
            cdp = context.new_cdp_session(page)
            class Page:
                def call(self, command, params=None, timeout=None):
                    return cdp.send(command, params or {})
                def evaluate(self, expression, timeout=None):
                    return page.evaluate(expression)
            agent = browser.BrowserAgent(profile='unused')
            agent.page = Page()
            agent._settle = lambda: page.wait_for_url('**/login_reg.php')
            page.goto(origin + '/member/')
            def prepare():
                return agent.owner_login_form({'origin': origin})['challenge']
            def submit(token):
                return agent.owner_login_submit({'challenge': token, 'account': 'fixture', 'password': 'test-value'})
            changed = prepare()
            page.eval_on_selector('form', "f => f.action='https://example.org/'")
            with self.assertRaises(browser.BrowserError): submit(changed)
            self.assertEqual(submitted, [])
            page.goto(origin + '/member/')
            valid = prepare()
            self.assertEqual(submit(valid), {'signedIn': True, 'outcome': 'signed_in'})
            self.assertEqual(submitted, ['id=fixture&passwd=test-value'])
            with self.assertRaises(browser.BrowserError): submit(valid)
            page.goto('https://example.org/member/')
            with self.assertRaises(browser.BrowserError): prepare()
            self.assertEqual(len(submitted), 1)
            chrome.close()
