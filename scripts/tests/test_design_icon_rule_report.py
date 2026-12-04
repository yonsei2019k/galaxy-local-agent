import importlib.util
import pathlib
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "design-icon-rule-report.py"
spec = importlib.util.spec_from_file_location("design_icon_rule_report", SCRIPT)
rule = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rule)


class IconRuleReportTest(unittest.TestCase):
    def test_counts_tiles_legacy_rows_and_web_leading_icons(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            kt = root / "app/src/main/java/x"
            kt.mkdir(parents=True)
            (kt / "A.kt").write_text(
                "@Composable\nfun ZipIconTile(icon: Int) {}\n"
                "// ZipIconTile(R.drawable.zi_x) in a comment\n"
                "fun a() { ZipIconTile(R.drawable.zi_home)\n  ZipRow(title = \"t\", icon = R.drawable.zi_x)\n"
                "  ZipListRow(\"t\", clay = R.drawable.zi_clay_file) }\n",
                encoding="utf-8")
            web = root / "web-ui/src"
            web.mkdir(parents=True)
            (web / "B.tsx").write_text(
                '<span className="work-icon"><Icon name="x" /></span>\n'
                '  <Icon name="group" /><span>연결</span><Icon name="chevronRight" className="row-chevron" />\n'
                '<button className="icon-button"><Icon name="menu" /></button>\n',
                encoding="utf-8")
            (web / "B.test.tsx").write_text('<span className="tile"><Icon name="x" /></span>\n', encoding="utf-8")
            result = rule.report(root)
        self.assertEqual(result["counts"], {
            "kotlin.ZipIconTile": 1, "kotlin.ZipMenuIcon": 0, "kotlin.lineIconRows": 1,
            "web.iconTiles": 1, "web.leadingLineIcons": 1,
        })
        self.assertEqual(result["total"], 4)
        self.assertEqual(result["places"]["kotlin.ZipIconTile"], ["app/src/main/java/x/A.kt:4"])

    def test_new_shared_components_follow_the_rule(self):
        # The design 2.0 web components themselves must not add to the count.
        result = rule.report()
        for key in ("web.iconTiles", "web.leadingLineIcons"):
            self.assertFalse([p for p in result["places"][key] if p.startswith("web-ui/src/ui/")], key)

    def test_repository_has_no_icon_rule_breaks(self):
        # Design 2.0 phase 3 drove the count to 0; keep it there (same as `design-icon-rule-report.py --max 0`).
        result = rule.report()
        self.assertEqual(result["total"], 0, result["places"])
        self.assertEqual(rule.main(["--max", "0"]), 0)

    def test_max_option(self):
        self.assertEqual(rule.main(["--max", "100000"]), 0)
        self.assertEqual(rule.main(["--max", "-1"]), 1)


if __name__ == "__main__":
    unittest.main()
