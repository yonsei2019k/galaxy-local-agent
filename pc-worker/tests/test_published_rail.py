"""Exercise published rail edition selection and workbook evidence offline."""
import unittest
from datetime import date
from io import BytesIO
from xml.etree import ElementTree as ET
from zipfile import ZipFile

import published_rail as rail


def workbook(rows):
    sheet = ET.Element(rail.X + "worksheet")
    data = ET.SubElement(sheet, rail.X + "sheetData")
    for index, values in enumerate(rows, start=1):
        row = ET.SubElement(data, rail.X + "row")
        for column, value in values.items():
            cell = ET.SubElement(row, rail.X + "c", r=f"{column}{index}", t="inlineStr")
            inline = ET.SubElement(cell, rail.X + "is")
            ET.SubElement(inline, rail.X + "t").text = value
    target = BytesIO()
    with ZipFile(target, "w") as zip_file:
        zip_file.writestr("xl/workbook.xml", f'<workbook xmlns="{rail.X[1:-1]}"><sheet name="경전선" xmlns:r="{rail.REL_ID[1:-3]}" r:id="rId1"/></workbook>')
        zip_file.writestr("xl/_rels/workbook.xml.rels", '<Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>')
        zip_file.writestr("xl/worksheets/sheet1.xml", ET.tostring(sheet))
    return target.getvalue()


ROWS = [
    {"A": "열차번호", "B": "편성", "C": "서울", "D": "창원중앙", "E": "비고",
     "G": "열차번호", "H": "편성", "I": "창원중앙", "J": "서울", "K": "비고(정차역)"},
    {"A": "10", "B": "KTX", "C": "0.5", "D": "0.625", "E": "금토일",
     "G": "11", "H": "KTX", "I": "21:45", "J": "00:15", "K": "매일"},
    {"A": "12", "B": "KTX", "C": "13:00", "D": "16:00", "E": "월화"},
    {"A": "13", "B": "KTX", "C": "14:00", "D": "0", "E": "매일"},
    {"A": "14", "B": "KTX", "C": "15:00", "D": "18:00", "E": "운행일 별도 공지"},
]


def edition(number, effective):
    return f"""<a onclick="JBCMS.downloadAttach('{rail.PAGE}', '{number}'); return false;"><b>{effective} 기준</b></a>"""


class PublishedRailTest(unittest.TestCase):
    def test_archive_whitespace_and_single_digit_dates_do_not_skip_applicable_editions(self):
        html = (edition("29", "2026. 09. 01.") +
                edition("27", "2026. 5. 15.").replace('onclick="', 'onclick=" \t ') +
                edition("7", "2019. 3. 8.").replace("기준", "기준<span>(#출근열차 포함)</span>") +
                edition("5", "2017. 12. 15."))

        def read(path, _):
            if path == rail.INDEX:
                return html.encode()
            self.assertTrue(path.endswith("&atchNo=27"))
            return workbook(ROWS)

        status, result = rail.search({"query": "서울-창원중앙", "startDate": "2026-06-06"}, read)
        self.assertEqual(status, 200)
        self.assertEqual(result["editionEffectiveDate"], "2026-05-15")
        self.assertTrue(result["items"])
        parser = rail.Editions()
        parser.feed(html)
        self.assertEqual(parser.editions[date(2019, 3, 8)], {"7"})

    def test_edition_direction_and_publication_limits(self):
        def read(path, limit):
            if path == rail.INDEX:
                return "".join([edition("8", "2027. 01. 01."), edition("29", "2026. 09. 01."),
                                edition("5", "2017. 12. 15.")]).encode()
            self.assertTrue(path.endswith("&atchNo=29"))
            return workbook(ROWS)

        status, result = rail.search(
            {"query": "서울역-창원중앙역", "startDate": "2026-12-12", "startTime": "12:00"}, read
        )
        self.assertEqual(status, 200)
        self.assertEqual(result["editionEffectiveDate"], "2026-09-01")
        self.assertEqual([(row["trainNumber"], row["departureTime"], row["publishedWeekdayMatches"])
                          for row in result["items"]], [("10", "12:00", True), ("14", "15:00", None)])
        for key in ("dateSpecificOperationVerified", "availabilityVerified", "liveFareVerified", "purchaseExecuted"):
            self.assertIs(result[key], False)

    def test_reverse_and_overnight(self):
        rows = rail.timetable(workbook(ROWS), "창원중앙", "서울", date(2026, 12, 12), "20:00")
        self.assertEqual([(r["trainNumber"], r["arrivalTime"], r["arrivalDayOffset"]) for r in rows],
                         [("11", "00:15", 1)])
        self.assertEqual(rail.timetable(workbook(ROWS), "서울", "창원중앙", date(2026, 12, 12), "15:01"), [])

    def test_invalid_query_and_unreadable_published_file(self):
        query = {"query": "서울-창원중앙", "startDate": "2026-12-12"}
        for extra in ({"startTime": "25:00"}, {"page": True}, {"endDate": "2026-12-13"},
                      {"startDate": "2026-02-31"}, {"query": "서울-서울역"}):
            self.assertEqual(rail.search(query | extra, lambda *_: self.fail("network"))[0], 400)
        status, result = rail.search(query, lambda path, _: edition("29", "2026. 09. 01.").encode()
                                     if path == rail.INDEX else b"unexpected HTML")
        self.assertEqual((status, result["code"]), (502, "RAIL_TIMETABLE_UNREADABLE"))

    def test_conflicting_editions_are_not_guessed(self):
        html = edition("29", "2026. 09. 01.") + edition("30", "2026. 09. 01.")
        def read(path, _):
            self.assertEqual(path, rail.INDEX)
            return html.encode()
        status, result = rail.search({"query": "서울-부산", "startDate": "2026-12-12"}, read)
        self.assertEqual((status, result["code"]), (200, "RAIL_EDITION_UNAVAILABLE"))

    def test_unsupported_historical_format_keeps_the_correct_official_document(self):
        for header, format_name in ((b"%PDF-1.4", "pdf"), (bytes.fromhex("d0cf11e0a1b11ae1"), "ole")):
            with self.subTest(header=header):
                def read(path, _):
                    if path == rail.INDEX:
                        return (edition("27", "2026. 5. 15.") + edition("24", "2026. 2. 25.")).encode()
                    self.assertTrue(path.endswith("&atchNo=27"))
                    return header

                status, result = rail.search({"query": "서울-부산", "startDate": "2026-06-06"}, read)
                self.assertEqual((status, result["code"]), (200, "RAIL_EDITION_FORMAT_UNSUPPORTED"))
                self.assertEqual(result["editionEffectiveDate"], "2026-05-15")
                self.assertEqual(result["documentFormat"], format_name)
                self.assertTrue(result["documentUrl"].endswith("&atchNo=27"))
                self.assertNotIn("items", result)
