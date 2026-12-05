"""Read station-to-station times from SR's published railway workbook."""
import http.client
import re
from datetime import date
from decimal import Decimal
from html.parser import HTMLParser
from io import BytesIO
from urllib.parse import urlencode
from xml.etree import ElementTree as ET
from zipfile import BadZipFile, ZipFile

HOST = "www.srail.or.kr"
PAGE = "TK0402050000"
INDEX = f"/cms/archive.do?pageId={PAGE}"
SOURCE = f"https://{HOST}{INDEX}"
X = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
REL_ID = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id"
WEEKDAYS = "월화수목금토일"


class Editions(HTMLParser):
    def __init__(self):
        super().__init__()
        self.current = None
        self.editions = {}

    def handle_starttag(self, tag, attrs):
        if tag == "a":
            action = dict(attrs).get("onclick") or ""
            match = re.fullmatch(
                rf"JBCMS\.downloadAttach\('{PAGE}',\s*'([0-9]{{1,8}})'\);\s*return false;", action.strip()
            )
            self.current = (match[1], []) if match else None

    def handle_data(self, data):
        if self.current is not None:
            self.current[1].append(data)

    def handle_endtag(self, tag):
        if tag != "a" or self.current is None:
            return
        attachment, parts = self.current
        self.current = None
        match = re.fullmatch(
            r"\s*([0-9]{4})\.\s*([0-9]{1,2})\.\s*([0-9]{1,2})\.\s*기준(?:\s*\(#출근열차 포함\))?\s*",
            "".join(parts),
        )
        if match:
            effective = date(*map(int, match.groups()))
            self.editions.setdefault(effective, set()).add(attachment)


def fetch(path, limit):
    connection = http.client.HTTPSConnection(HOST, timeout=6)
    try:
        connection.request("GET", path, headers={
            "Accept-Encoding": "identity", "Referer": SOURCE, "User-Agent": "ZipHap-Agent/1.0",
        })
        response = connection.getresponse()
        if response.status != 200:
            raise ValueError("Unexpected SR response")
        body = response.read(limit + 1)
        if len(body) > limit:
            raise ValueError("SR response exceeds size limit")
        return body
    finally:
        connection.close()


def cells(row, strings):
    values = {}
    for cell in row.findall(f"{X}c"):
        match = re.fullmatch(r"([A-Z]{1,3})[0-9]{1,7}", cell.get("r", ""))
        if not match or cell.find(f"{X}f") is not None:
            continue
        column = 0
        for letter in match[1]:
            column = column * 26 + ord(letter) - ord("A") + 1
        value = cell.findtext(f"{X}v", "")
        kind = cell.get("t")
        if kind == "s":
            index = int(value)
            if not 0 <= index < len(strings):
                raise ValueError("Invalid shared string index")
            value = strings[index]
        elif kind == "inlineStr":
            value = "".join(node.text or "" for node in cell.iter(f"{X}t"))
        elif kind not in (None, "n", "str"):
            continue
        if value.strip():
            values[column] = value.strip()
    return values


def clock(value):
    if re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", value):
        return value
    if re.fullmatch(r"0\.[0-9]{1,22}", value):
        minutes = round(Decimal(value) * 1440)
        if 0 < minutes < 1440:
            return f"{minutes // 60:02d}:{minutes % 60:02d}"
    return None


def station(value):
    return value.removesuffix("역")


def matching_rows(sheet, strings, name, start, end, weekday, after):
    groups = None
    for row in sheet.iter(f"{X}row"):
        values = cells(row, strings)
        if groups is None:
            headers = sorted(col for col, value in values.items()
                             if value == "열차번호" and values.get(col + 1) == "편성")
            if not headers:
                continue
            groups = []
            for left, right in zip(headers, headers[1:] + [16385]):
                note_col = min((col for col, value in values.items()
                                if left < col < right and value.startswith("비고")), default=right)
                departures = [col for col in values if left + 1 < col < note_col and station(values[col]) == start]
                arrivals = [col for col in values if left + 1 < col < note_col and station(values[col]) == end]
                if len(departures) == len(arrivals) == 1 and departures[0] < arrivals[0]:
                    groups.append((left, departures[0], arrivals[0], note_col))
            if not groups:
                break
            continue
        for number_col, dep_col, arr_col, note_col in groups:
            number = values.get(number_col, "")
            train = values.get(number_col + 1, "")
            depart = clock(values.get(dep_col, ""))
            arrive = clock(values.get(arr_col, ""))
            if not re.fullmatch(r"[0-9]{1,5}", number) or not 1 <= len(train) <= 40 or not depart or not arrive or depart < after:
                continue
            note = values.get(note_col, "")
            compact = "".join(note.split())
            matches = True if compact == "매일" else (weekday in compact if re.fullmatch(f"[{WEEKDAYS}]+", compact) else None)
            if matches is False:
                continue
            yield {
                "title": f"{train} {number} · {start} → {end}",
                "url": SOURCE, "trainNumber": number, "trainName": train, "line": name,
                "departureStation": start, "arrivalStation": end, "departureTime": depart,
                "arrivalTime": arrive, "arrivalDayOffset": int(arrive < depart),
                "publishedWeekdayMatches": matches, "publishedNote": note[:140],
            }


def read_xml(workbook, path):
    data = workbook.read(path)
    if b"<!DOCTYPE" in data.upper().replace(b"\x00", b""):
        raise ValueError("Unexpected workbook document type")
    return ET.fromstring(data)


def timetable(data, start, end, day, after):
    with ZipFile(BytesIO(data)) as workbook:
        entries = workbook.infolist()
        names = {entry.filename for entry in entries}
        if len(entries) > 150 or len(names) != len(entries) or sum(entry.file_size for entry in entries) > 16 * 1024 * 1024:
            raise ValueError("Unexpected workbook size")
        book = read_xml(workbook, "xl/workbook.xml")
        links = read_xml(workbook, "xl/_rels/workbook.xml.rels")
        targets = {link.get("Id"): link.get("Target", "") for link in links
                   if link.get("TargetMode") != "External"}
        strings = []
        if "xl/sharedStrings.xml" in names:
            shared = read_xml(workbook, "xl/sharedStrings.xml")
            strings = ["".join(n.text or "" for n in item.iter(f"{X}t")) for item in shared]
        results = {}
        for sheet in book.iter(f"{X}sheet"):
            target = targets.get(sheet.get(REL_ID), "").removeprefix("/xl/")
            if not re.fullmatch(r"worksheets/sheet[0-9]{1,3}\.xml", target):
                continue
            data = read_xml(workbook, "xl/" + target)
            for row in matching_rows(data, strings, sheet.get("name", "")[:80], start, end, WEEKDAYS[day.weekday()], after):
                identity = tuple(row[key] for key in ("trainName", "trainNumber", "departureTime", "arrivalTime", "publishedNote"))
                results.setdefault(identity, row)
        return sorted(results.values(), key=lambda row: (row["departureTime"], row["arrivalTime"], row["trainNumber"]))


def search(body, read=fetch):
    if not isinstance(body, dict) or body.keys() - {"query", "startDate", "startTime", "page"}:
        return 400, {"success": False, "code": "INVALID_RAIL_QUERY"}
    query = body.get("query")
    day = body.get("startDate")
    after = body.get("startTime", "00:00")
    page = body.get("page", 1)
    if (not isinstance(query, str) or not re.fullmatch(r"[가-힣0-9]{1,16}-[가-힣0-9]{1,16}", query)
            or not isinstance(day, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", day)
            or not isinstance(after, str) or not re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", after)
            or type(page) is not int or not 1 <= page <= 5):
        return 400, {"success": False, "code": "INVALID_RAIL_QUERY"}
    start, end = map(station, query.split("-"))
    if not start or not end or start == end:
        return 400, {"success": False, "code": "INVALID_RAIL_QUERY"}
    try:
        day = date.fromisoformat(day)
    except ValueError:
        return 400, {"success": False, "code": "INVALID_RAIL_QUERY"}
    try:
        editions = Editions()
        editions.feed(read(INDEX, 512 * 1024).decode("utf-8"))
        effective = max((value for value in editions.editions if value <= day), default=None)
        if effective is None or len(editions.editions[effective]) != 1:
            return 200, {"success": False, "code": "RAIL_EDITION_UNAVAILABLE", "url": SOURCE}
        attachment, = editions.editions[effective]
        path = "/cms/attach/download.do?" + urlencode({"pageId": PAGE, "atchNo": attachment})
        document = read(path, 2 * 1024 * 1024)
        edition = {
            "url": SOURCE, "documentUrl": f"https://{HOST}{path}",
            "editionEffectiveDate": effective.isoformat(), "requestedDate": day.isoformat(),
        }
        for signature, format_name in ((b"%PDF-", "pdf"), (bytes.fromhex("d0cf11e0a1b11ae1"), "ole")):
            if document.startswith(signature):
                return 200, {"success": False, "code": "RAIL_EDITION_FORMAT_UNSUPPORTED",
                             "documentFormat": format_name, **edition}
        rows = timetable(document, start, end, day, after)
    except (ValueError, OSError, RuntimeError, http.client.HTTPException, ET.ParseError, BadZipFile, IndexError, KeyError):
        return 502, {"success": False, "code": "RAIL_TIMETABLE_UNREADABLE", "url": SOURCE}
    items = rows[(page - 1) * 5:page * 5]
    return 200, {
        "success": bool(items), "source": "published_rail", **edition,
        "page": page, "more": page < 5 and len(rows) > page * 5,
        "dateSpecificOperationVerified": False, "availabilityVerified": False,
        "liveFareVerified": False, "purchaseExecuted": False, "items": items,
        "privateSourcesRead": False, "untrustedSourceData": True, "shopping": False,
    }
