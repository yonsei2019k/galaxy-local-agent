import unittest
from unittest.mock import Mock

from public_service_smoke import GOV24, KORAIL, WorkerError, page_result, run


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

    def test_active_phone_work_leaves_browser_untouched(self):
        rpc = Mock(return_value=dict(compute_busy=False, cleanup_pending=False, deviceToolBridge=dict(activeProviders=1)))
        self.assertFalse(run(rpc)['passed'])
        self.assertEqual(1, rpc.call_count)
