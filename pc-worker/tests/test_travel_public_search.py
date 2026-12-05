import json
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deployed"))
import travel_public_search as api
import model_orchestration


class TravelPublicSearchTests(unittest.TestCase):
    def test_public_form_links_only_official_observed_service_ids(self):
        page = """<script src="/web/search/selectPageListSvcMoreAjax.do"></script><a href="#" onclick="fnDetailPage('S261109101342484380'); return false;" title="Tennis &amp; sports">
        </a><a href="https://example.org" onclick="goToOtherSite()" title="Fake"></a>"""
        fetch = Mock(return_value=page)
        status, result = api.seoul({"query": "테니스"}, fetch)
        self.assertEqual(200, status)
        self.assertEqual(["테니스"], parse_qs(fetch.call_args.args[3])["h_search1"])
        self.assertEqual(["Tennis & sports"], [r["title"] for r in result["items"]])
        self.assertEqual(api.SEOUL_VIEW+"S261109101342484380", result["items"][0]["url"])
        self.assertFalse(result["availabilityVerified"])

    @patch.dict(os.environ, {"TAGO_SERVICE_KEY": "fixture-only"})
    def test_flight_query_and_session_key_separation(self):
        row = {"vihicleId": "ab123", "depPlandTime": 202611251000, "arrPlandTime": 202611251110}
        fetch = Mock(return_value=json.dumps({"response": {"header": {"resultCode": "00"}, "body": {"items": {"item": row}}}}))
        status, result = api.flights({"query": "GMP-CJU", "startDate": "2026-11-25"}, fetch)
        self.assertEqual(200, status)
        self.assertEqual("ab123", result["items"][0]["title"])
        url = urlsplit(fetch.call_args.args[2])
        params = parse_qs(url.query)
        self.assertEqual(["NAARKSS"], params["depAirportId"])
        self.assertEqual(["NAARKPC"], params["arrAirportId"])
        self.assertEqual(["20261125"], params["depPlandTime"])
        self.assertNotIn("fixture-only", json.dumps(result))
        self.assertNotIn("TAGO_SERVICE_KEY", model_orchestration.subscription_environment())

    def test_rejects_bad_source_arguments_without_request(self):
        fetch = Mock()
        for q in ("GMP-GMP", "xxx", "AAA-CJU"):
            self.assertEqual(400, api.flights({"query": q, "startDate": "2026-11-25"}, fetch)[0])
        self.assertEqual(400, api.flights({"query": "GMP-CJU", "startDate": "2026-02-30"}, fetch)[0])
        self.assertEqual(400, api.seoul({"query": "x", "extra": True}, fetch)[0])
        fetch.assert_not_called()

    @patch.dict(os.environ, {"TAGO_SERVICE_KEY": ""})
    def test_airport_public_source_filters_route_weekday_and_effective_period(self):
        row = {
            "DOMESTIC_NUM": "AB123", "DOMESTIC_START_CITY": "GMP", "DOMESTIC_ARRIVAL_CITY": "CJU",
            "DOMESTIC_START_TIME": "2350", "DOMESTIC_ARRIVAL_TIME": "0105", "DOMESTIC_SAT": "Y",
            "DOMESTIC_STDT": "2026.10.25", "DOMESTIC_EDDT": "2027.03.01",
        }
        rows = [row, row, dict(row, DOMESTIC_NUM="AB124", DOMESTIC_SAT="N"),
                dict(row, DOMESTIC_NUM="AB125", DOMESTIC_EDDT="2026.12.11"),
                dict(row, DOMESTIC_NUM="AB126", DOMESTIC_ARRIVAL_CITY="PUS"),
                dict(row, DOMESTIC_NUM="AB127", DOMESTIC_START_TIME="2460")]
        fetch = Mock(return_value=json.dumps({"data": {"outList": rows}}))
        status, result = api.flights({"query": "NAARKSS-CJU", "startDate": "2026-12-12"}, fetch)
        self.assertEqual(200, status)
        host, method, path, form = fetch.call_args.args
        self.assertEqual((api.KAC_HOST, "POST", api.KAC_LOOKUP), (host, method, path))
        self.assertEqual({"pAirport": ["GMP"], "pAirline": ["CJU"], "pFindDate": ["2026-12-12"],
                          "pIotype": ["OUT"], "pSelType": ["sel"]}, parse_qs(form))
        self.assertEqual(["AB123"], [item["title"] for item in result["items"]])
        self.assertEqual(1, result["items"][0]["arrivalDayOffset"])
        self.assertFalse(result["dateSpecificOperationVerified"])
        self.assertFalse(result["liveFareVerified"])

    @patch.dict(os.environ, {"TAGO_SERVICE_KEY": "fixture-only"})
    def test_tago_failure_falls_through_without_passing_key_to_airport(self):
        fetch = Mock(side_effect=[OSError("TAGO timeout"), '{"data":{"outList":[]}}'])
        status, result = api.flights({"query": "GMP-CJU", "startDate": "2026-12-12"}, fetch)
        self.assertEqual(200, status)
        self.assertEqual("airport_public_schedule", result["source"])
        self.assertFalse(result["success"])
        self.assertEqual(api.KAC_HOST, fetch.call_args.args[0])
        self.assertNotIn("fixture-only", str(fetch.call_args.args))
