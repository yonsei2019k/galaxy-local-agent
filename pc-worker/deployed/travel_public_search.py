"""Read domestic flight schedules and the public Seoul reservation site. No booking actions."""
import datetime as dt
from html.parser import HTMLParser
import http.client
import json
import os
import re
from urllib.parse import urlencode

TAGO_INFO = "https://www.data.go.kr/data/15098526/openapi.do"
KAC_HOST = "www.airport.co.kr"
KAC_SCHEDULE = f"https://{KAC_HOST}/gimpo/cms/frCon/index.do?MENU_ID=1060&CONTENTS_NO=2"
KAC_LOOKUP = "/gimpo/ajaxf/frFlightSchSvc/getFilghtSchDomestic.do"
KAC_WEEKDAYS = ("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
SEOUL_VIEW = "https://yeyak.seoul.go.kr/web/reservation/selectReservView.do?rsv_svc_id="
AIRPORTS = {"GMP": "NAARKSS", "CJU": "NAARKPC", "PUS": "NAARKPK", "CJJ": "NAARKTU",
            "TAE": "NAARKTN", "KWJ": "NAARKJJ", "USN": "NAARKPU", "RSU": "NAARKJY",
            "ICN": "NAARKSI", "MWX": "NAARKJB", "HIN": "NAARKPS", "KUV": "NAARKJK",
            "WJU": "NAARKNW", "KPO": "NAARKTH", "YNY": "NAARKNY"}
IATA_BY_TAGO = {tago: iata for iata, tago in AIRPORTS.items()}
FLIGHT_READ_ERRORS = (OSError, ValueError, KeyError, TypeError, AttributeError, http.client.HTTPException)


def configured():
    return bool(os.environ.get("TAGO_SERVICE_KEY", "").strip())


def fetch(host, method, path, form=None):
    conn = http.client.HTTPSConnection(host, timeout=5)
    try:
        headers = {"User-Agent": "ZipHap.Agent/1.0"}
        if form:
            headers["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8"
        conn.request(method, path, body=form, headers=headers)
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError("upstream status")
        data = response.read(512 * 1024 + 1)
        if len(data) > 512 * 1024:
            raise ValueError("response too large")
        return data.decode("utf-8-sig")
    finally:
        conn.close()


def result(rows, query, **attributes):
    return 200, dict(success=bool(rows), items=rows, query=query, untrustedSourceData=True,
                     availabilityVerified=False, purchaseExecuted=False, **attributes)


def flights(body, request=fetch):
    if not isinstance(body, dict) or set(body) - {"query", "startDate", "page"}:
        return 400, {"error": "INVALID_ARGUMENTS"}
    query, day, page = body.get("query"), body.get("startDate"), body.get("page", 1)
    if not isinstance(query, str) or not re.fullmatch(r"(?:[A-Z]{3}|NAARK[A-Z]{2})-(?:[A-Z]{3}|NAARK[A-Z]{2})", query):
        return 400, {"error": "INVALID_ARGUMENTS"}
    dep, arr = (AIRPORTS.get(code, code) for code in query.split("-"))
    try:
        if not isinstance(day, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", day):
            raise ValueError()
        date = dt.date.fromisoformat(day)
        if dep == arr or any(not re.fullmatch(r"NAARK[A-Z]{2}", x) for x in (dep, arr)) or type(page) != int or not 1 <= page <= 5:
            raise ValueError()
    except ValueError:
        return 400, {"error": "INVALID_ARGUMENTS"}
    if configured():
        try:
            rows = tago_flight_rows(dep, arr, date, page, request)
            if rows:
                return result(rows, query, departureDate=day, page=page, source="tago_flights")
        except FLIGHT_READ_ERRORS:
            pass
    dep_iata, arr_iata = IATA_BY_TAGO.get(dep), IATA_BY_TAGO.get(arr)
    if not dep_iata or not arr_iata:
        return 502, {"error": "DOMESTIC_FLIGHT_SCHEDULE_UNAVAILABLE"}
    try:
        rows = kac_flight_rows(dep_iata, arr_iata, date, request)
    except FLIGHT_READ_ERRORS:
        return 502, {"error": "DOMESTIC_FLIGHT_SCHEDULE_UNAVAILABLE"}
    return result(rows[(page - 1) * 5:page * 5], query, source="airport_public_schedule",
                  departureDate=day, page=page, more=page < 5 and len(rows) > page * 5,
                  departureAirport=dep_iata, arrivalAirport=arr_iata,
                  dateSpecificOperationVerified=False, liveFareVerified=False,
                  shopping=False, privateSourcesRead=False)


def tago_flight_rows(dep, arr, date, page, request):
    params = dict(serviceKey=os.environ["TAGO_SERVICE_KEY"], pageNo=page, numOfRows=5, _type="json",
                  depAirportId=dep, arrAirportId=arr, depPlandTime=date.strftime("%Y%m%d"))
    data = json.loads(request("apis.data.go.kr", "GET", "/1613000/DmstcFlightNvgInfo/GetFlightOpratInfoList?" + urlencode(params)))["response"]
    if data["header"]["resultCode"] != "00":
        raise ValueError("unsuccessful flight response")
    items = data["body"].get("items") or {}
    rows = items.get("item", [])
    if isinstance(rows, dict):
        rows = [rows]
    if not isinstance(rows, list):
        raise ValueError("invalid flight rows")
    fields = ("vihicleId", "airlineNm", "depAirportNm", "arrAirportNm", "depPlandTime", "arrPlandTime")
    out = []
    for row in rows[:5]:
        entry = {f: str(row[f])[:100] for f in fields if isinstance(row.get(f), (str, int))}
        if not entry.get("vihicleId") or not entry.get("depPlandTime", "").startswith(params["depPlandTime"]):
            continue
        out.append(dict(entry, title=entry["vihicleId"], url=TAGO_INFO, source="국토교통부 TAGO"))
    return out


def kac_flight_rows(dep, arr, date, request):
    form = urlencode(dict(pSelType="sel", pFindDate=date.isoformat(), pAirport=dep, pAirline=arr, pIotype="OUT"))
    rows = json.loads(request(KAC_HOST, "POST", KAC_LOOKUP, form))["data"]["outList"]
    if not isinstance(rows, list):
        raise ValueError("invalid public schedule rows")
    output = {}
    for row in rows:
        if not isinstance(row, dict) or row.get("DOMESTIC_START_CITY") != dep or row.get("DOMESTIC_ARRIVAL_CITY") != arr:
            continue
        if row.get("DOMESTIC_" + KAC_WEEKDAYS[date.weekday()]) != "Y":
            continue
        values = [row.get("DOMESTIC_" + field) for field in ("NUM", "START_TIME", "ARRIVAL_TIME", "STDT", "EDDT")]
        if not all(isinstance(value, str) for value in values):
            continue
        flight, start, end, first, last = values
        if not re.fullmatch(r"[A-Z0-9]{2}[0-9]{1,5}[A-Z]?", flight):
            continue
        if not all(re.fullmatch(r"(?:[01][0-9]|2[0-3])[0-5][0-9]", clock) for clock in (start, end)):
            continue
        try:
            effective = dt.date.fromisoformat(first.replace(".", "-"))
            expires = dt.date.fromisoformat(last.replace(".", "-"))
        except ValueError:
            continue
        if not effective <= date <= expires:
            continue
        output[(start, flight, end)] = dict(
            title=flight, vihicleId=flight, departureAirport=dep, arrivalAirport=arr,
            departureTime=f"{start[:2]}:{start[2:]}", arrivalTime=f"{end[:2]}:{end[2:]}",
            arrivalDayOffset=int(end < start), publishedFrom=effective.isoformat(),
            publishedThrough=expires.isoformat(), url=KAC_SCHEDULE, source="한국공항공사 국내선 운항스케줄",
        )
    return [row for _, row in sorted(output.items())]


class SeoulListings(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.rows = {}

    def handle_starttag(self, tag, attrs):
        if tag != "a" or len(self.rows) >= 5:
            return
        a = dict(attrs)
        target = re.fullmatch(r"\s*fnDetailPage\('([Ss][0-9]{12,24})'\);\s*return false;\s*", a.get("onclick") or "")
        title = " ".join((a.get("title") or "").split())[:180]
        if target and title:
            sid = target[1]
            self.rows[sid] = dict(title=title, serviceId=sid, url=SEOUL_VIEW+sid, source="서울특별시 공공서비스예약")


def seoul(body, request=fetch):
    query = body.get("query") if isinstance(body, dict) else None
    if not isinstance(query, str) or set(body) != {"query"} or not 1 <= len(query.strip()) <= 50 or any(ord(c) < 32 for c in query):
        return 400, {"error": "INVALID_ARGUMENTS"}
    try:
        page = request("yeyak.seoul.go.kr", "POST", "/web/search/selectPageListTotalSearch.do", urlencode({"h_search1": query.strip()}))
        if "selectPageListSvcMoreAjax.do" not in page:
            raise ValueError("not a Seoul search results page")
        parser = SeoulListings()
        parser.feed(page)
        return result(list(parser.rows.values()), query, partial=True)
    except (OSError, ValueError, http.client.HTTPException):
        return 502, {"error": "SEOUL_RESERVATIONS_UNAVAILABLE"}
