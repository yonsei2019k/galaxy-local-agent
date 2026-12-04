import unittest
from unittest.mock import Mock

from public_service_smoke import GOV24, KORAIL, SRT, WorkerError, korail_notice_close, page_result, run


class ServiceSmoke(unittest.TestCase):
    def test_requires_current_page_and_usable_controls(self):
        _, url, required = GOV24
        page = dict(url=url, snapshotId='snapshot', elements=[dict(tag='a', label='발급하기', ref='e1')])
        self.assertEqual('verified', page_result(page, url, required)['status'])
        for changed in (dict(url=url.split('?')[0]), dict(loginRequired=True), dict(text='발급하기', elements=[]),
                        dict(elements=[dict(page['elements'][0], disabled=True)])):
            self.assertNotEqual('verified', page_result(dict(page, **changed), url, required)['status'])
        self.assertEqual(['발급하기'], page_result(dict(page, elements=[]), url, required)['missingControls'])

    def test_worker_failure_never_leaks_data_and_releases_only_the_probe(self):
        idle = dict(compute_busy=False, cleanup_pending=False, deviceToolBridge=dict(activeProviders=0))
        rpc = Mock(side_effect=[idle, OSError('private response'), WorkerError('PC_BUSY'), {'closed': True}])
        report = run(rpc)
        self.assertFalse(report['passed'])
        self.assertTrue(report['sessionReleased'])
        self.assertNotIn('private response', str(report))
        opened = rpc.call_args_list[1].args[1]
        self.assertEqual(KORAIL[1], opened['url'])
        self.assertEqual(('/v1/browser/release', {'work': opened['work']}), rpc.call_args_list[-1].args)

    def test_korail_notice_is_dismissed_once_and_the_form_is_read_again(self):
        _, url, _ = KORAIL
        notice = dict(url=url, snapshotId='notice', text='1일간 그만보기\n창닫기',
                      elements=[dict(tag='button', label='창닫기', ref='e1', needsApproval=False)])
        idle = dict(compute_busy=False, cleanup_pending=False, deviceToolBridge=dict(activeProviders=0))

        def page(service):
            _, address, controls = service
            return dict(url=address, snapshotId='form',
                        elements=[dict(tag=tag, label=label, ref=label) for tag, label in controls])

        for delayed in (False, True):
            with self.subTest(delayed=delayed):
                observations = [page(KORAIL), notice] if delayed else [notice]
                rpc = Mock(side_effect=[idle, *observations, {}, page(KORAIL),
                                        idle, page(SRT), page(SRT), idle, page(GOV24), page(GOV24),
                                        idle, page(KORAIL), page(KORAIL), {'closed': True}])
                result = run(rpc)
                self.assertTrue(result['passed'])
                self.assertEqual('notice_readback', result['results'][0]['stage'])
                work = rpc.call_args_list[1].args[1]['work']
                dismiss = 2 + int(delayed)
                self.assertEqual(('/v1/browser/act', dict(work=work, snapshotId='notice', action='click', ref='e1')),
                                 rpc.call_args_list[dismiss].args)
                self.assertEqual(('/v1/browser/read', dict(work=work)), rpc.call_args_list[dismiss + 1].args)

        for changed in (dict(url=SRT[1]), dict(loginRequired=True), dict(text='약관'),
                        dict(elements=[dict(notice['elements'][0], needsApproval=True)]),
                        dict(elements=[notice['elements'][0], dict(tag='button', label='동의')])):
            with self.subTest(changed=changed):
                self.assertIsNone(korail_notice_close(dict(notice, **changed), url))

    def test_active_phone_work_leaves_browser_untouched(self):
        rpc = Mock(return_value=dict(compute_busy=False, cleanup_pending=False, deviceToolBridge=dict(activeProviders=1)))
        self.assertFalse(run(rpc)['passed'])
        self.assertEqual(1, rpc.call_count)
