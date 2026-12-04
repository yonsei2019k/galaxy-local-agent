import importlib.util
import json
import pathlib
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "gen-design-tokens.py"
spec = importlib.util.spec_from_file_location("gen_design_tokens", SCRIPT)
gen = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gen)

SAMPLE = {
    "color": {"bg": "#F7F8FC", "cobalt": "#3355F0", "cobalt-text": "#2E4BE0"},
    "space": {"1": 4, "2": 8, "section": 24},
    "layout": {"gutter": 16},
    "fs": {"caption": 12, "body": 15, "hero": 28},
    "radius": {"card": 16, "pill": 999},
    "control": {"control-height": 52, "touch-min": 44},
    "shadow": {
        "card": [
            {"y": 1, "blur": 2, "rgb": "#171B33", "alpha": 0.04},
            {"y": 6, "blur": 20, "rgb": "#171B33", "alpha": 0.05},
        ],
        "sheet": [{"y": -8, "blur": 32, "rgb": "#171B33", "alpha": 0.12}],
    },
    "font": {"ui": "'SUIT Variable', system-ui, sans-serif"},
    "fw": {"bold": 700},
    "lh": {"body": 1.6},
    "ls": {"tight": -0.01},
}


class GenDesignTokensTest(unittest.TestCase):
    def test_generates_css_and_kotlin_from_json(self):
        css, kt = gen.generate(SAMPLE)
        self.assertIn("--color-cobalt: #3355F0;", css)
        self.assertIn("--space-1: 4px;", css)
        self.assertIn("--space-section: 24px;", css)
        self.assertIn("--gutter: 16px;", css)
        self.assertIn("--fs-hero: 28px;", css)
        self.assertIn("--radius-pill: 999px;", css)
        self.assertIn("--control-height: 52px;", css)
        self.assertIn("--touch-min: 44px;", css)
        self.assertIn("val Cobalt = Color(0xFF3355F0)", kt)
        self.assertIn("val CobaltText = Color(0xFF2E4BE0)", kt)
        self.assertIn("val Space1 = 4.dp", kt)
        self.assertIn("val SpaceSection = 24.dp", kt)
        self.assertIn("val Gutter = 16.dp", kt)
        self.assertIn("val FsCaption = 12.sp", kt)
        self.assertIn("val RadiusCard = 16.dp", kt)
        self.assertIn("val ControlHeight = 52.dp", kt)
        self.assertIn("val TouchMin = 44.dp", kt)

    def test_shadow_font_weight_line_height_letter_spacing(self):
        css, kt = gen.generate(SAMPLE)
        self.assertIn("--shadow-card: 0 1px 2px rgba(23,27,51,0.04), 0 6px 20px rgba(23,27,51,0.05);", css)
        self.assertIn("--shadow-sheet: 0 -8px 32px rgba(23,27,51,0.12);", css)
        self.assertIn("--font-ui: 'SUIT Variable', system-ui, sans-serif;", css)
        self.assertIn("--fw-bold: 700;", css)
        self.assertIn("--lh-body: 1.6;", css)
        self.assertIn("--ls-tight: -0.01em;", css)
        self.assertIn("val ShadowCard = listOf(ZipShadow(1.dp, 2.dp, Color(0x0A171B33)), ZipShadow(6.dp, 20.dp, Color(0x0D171B33)))", kt)
        self.assertIn("val ShadowSheet = listOf(ZipShadow(-8.dp, 32.dp, Color(0x1F171B33)))", kt)
        self.assertIn("const val FwBold = 700", kt)
        self.assertIn("const val LhBody = 1.6f", kt)
        self.assertIn("const val LsTight = -0.01f", kt)

    def test_rejects_bad_hex(self):
        bad = {**SAMPLE, "color": {"cobalt": "#33F"}}
        with self.assertRaises(ValueError):
            gen.generate(bad)

    def test_rejects_unknown_top_level_group(self):
        with self.assertRaisesRegex(ValueError, "unknown token group"):
            gen.generate({**SAMPLE, "colour": {"x": "#FFFFFF"}})

    def test_rejects_bad_shadow_font_and_weight(self):
        with self.assertRaises(ValueError):
            gen.generate({"shadow": {"card": [{"y": 1, "blur": -2, "rgb": "#171B33", "alpha": 0.1}]}})
        with self.assertRaises(ValueError):
            gen.generate({"shadow": {"card": [{"y": 1, "blur": 2, "rgb": "#171B33", "alpha": 2}]}})
        with self.assertRaises(ValueError):
            gen.generate({"shadow": {"card": []}})
        with self.assertRaises(ValueError):
            gen.generate({"font": {"ui": "x; } body { color: red"}})
        with self.assertRaises(ValueError):
            gen.generate({"fw": {"bold": 70}})
        with self.assertRaises(ValueError):
            gen.generate({"control": {"touch-min": -1}})

    def test_output_is_stable(self):
        self.assertEqual(gen.generate(SAMPLE), gen.generate(SAMPLE))
        self.assertEqual(
            [s.encode() for s in gen.generate(SAMPLE)],
            [s.encode() for s in gen.generate(SAMPLE)],
        )

    def test_shared_page_and_surface_tokens(self):
        tokens = json.loads(gen.SOURCE.read_text(encoding="utf-8"))
        self.assertEqual(tokens["color"]["bg"], "#F7F6F3")
        self.assertEqual(tokens["color"]["surface"], "#FFFFFF")
        for name in ("surface-sunken", "divider", "text-sub", "text-faint"):
            self.assertIn(name, tokens["color"])
        for group in ("shadow", "font", "fw", "lh", "ls", "control", "layout"):
            self.assertIn(group, tokens)

    def test_text_sub_and_faint_pass_aa_on_surface_and_bg(self):
        def lum(h):
            c = [int(h[i:i + 2], 16) / 255 for i in (1, 3, 5)]
            c = [x / 12.92 if x <= 0.03928 else ((x + 0.055) / 1.055) ** 2.4 for x in c]
            return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]

        def ratio(a, b):
            hi, lo = sorted((lum(a), lum(b)), reverse=True)
            return (hi + 0.05) / (lo + 0.05)

        colors = json.loads(gen.SOURCE.read_text(encoding="utf-8"))["color"]
        for bg in ("surface", "bg", "surface-sunken"):
            self.assertGreaterEqual(ratio(colors["text-sub"], colors[bg]), 4.5)
            self.assertGreaterEqual(ratio(colors["text-faint"], colors[bg]), 4.5)

    def test_design2_type_scale_and_deprecation_comments(self):
        sample = {**SAMPLE,
                  "type": {"title": {"size": 17, "weight": 700, "line": 24},
                           "small": {"size": 12, "weight": 400, "line": 16, "weight-strong": 600}},
                  "deprecated": {"fs.caption": "use type small"}}
        css, kt = gen.generate(sample)
        self.assertIn("--type-title-size: 17px;", css)
        self.assertIn("--type-title-weight: 700;", css)
        self.assertIn("--type-small-weight-strong: 600;", css)
        self.assertIn("val TypeTitleSize = 17.sp", kt)
        self.assertIn("const val TypeTitleWeight = 700", kt)
        self.assertIn("val TypeSmallLine = 16.sp", kt)
        self.assertIn("--fs-caption: 12px; /* deprecated: use type small */", css)
        self.assertIn("val FsCaption = 12.sp // deprecated: use type small", kt)

    def test_rejects_bad_type_and_deprecation(self):
        for bad in ({"title": {"size": 17, "weight": 700}}, {"title": {"size": 17, "weight": 750, "line": 24}},
                    {"title": {"size": 17, "weight": 700, "line": 12}}, {"title": {"size": 17, "weight": 700, "line": 24, "x": 1}}):
            with self.assertRaises(ValueError):
                gen.generate({**SAMPLE, "type": bad})
        with self.assertRaisesRegex(ValueError, "names no token"):
            gen.generate({**SAMPLE, "deprecated": {"fs.missing": "x"}})
        with self.assertRaises(ValueError):
            gen.generate({**SAMPLE, "deprecated": {"fs.caption": "a */ b"}})

    def test_design2_tokens_in_source(self):
        tokens = json.loads(gen.SOURCE.read_text(encoding="utf-8"))
        scale = {name: (spec["size"], spec["weight"]) for name, spec in tokens["type"].items()}
        self.assertEqual(scale, {"display": (28, 900), "title": (17, 700), "body": (15, 400), "small": (12, 400)})
        self.assertEqual(tokens["type"]["small"]["weight-strong"], 600)
        self.assertEqual([tokens["space"][k] for k in ("1", "2", "3", "4", "6")], [4, 8, 12, 16, 24])
        self.assertEqual((tokens["layout"]["row-gap"], tokens["layout"]["group-gap"]), (4, 24))
        self.assertEqual((tokens["radius"]["card"], tokens["radius"]["pill"]), (20, 999))
        self.assertEqual((tokens["color"]["page"], tokens["color"]["group"]), ("#FFFFFF", "#F4F4F7"))
        self.assertEqual((tokens["control"]["clay-icon"], tokens["control"]["touch-min"]), (28, 48))
        for tone in ("ok", "attention", "neutral"):
            self.assertIn(f"status-{tone}", tokens["color"])
            self.assertIn(f"status-{tone}-soft", tokens["color"])

    def test_design2_text_pairs_pass_aa(self):
        def lum(h):
            c = [int(h[i:i + 2], 16) / 255 for i in (1, 3, 5)]
            c = [x / 12.92 if x <= 0.03928 else ((x + 0.055) / 1.055) ** 2.4 for x in c]
            return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]

        def ratio(a, b):
            hi, lo = sorted((lum(a), lum(b)), reverse=True)
            return (hi + 0.05) / (lo + 0.05)

        c = json.loads(gen.SOURCE.read_text(encoding="utf-8"))["color"]
        pairs = [("text-strong", "page"), ("text-strong", "group"), ("text-secondary", "page"), ("text-secondary", "group"),
                 ("on-primary", "primary"), ("text-strong", "group-pressed")]
        pairs += [(f"status-{t}", f"status-{t}-soft") for t in ("ok", "attention", "neutral")]
        for fg, bg in pairs:
            self.assertGreaterEqual(ratio(c[fg], c[bg]), 4.5, (fg, bg))


class CheckModeTest(unittest.TestCase):
    def run_check(self, css_bytes, kt_bytes, stale_colors=False):
        with tempfile.TemporaryDirectory() as d:
            d = pathlib.Path(d)
            tokens = d / "tokens.json"
            tokens.write_text(json.dumps(SAMPLE), encoding="utf-8")
            css_out, kt_out = d / "tokens.css", d / "ZipHapTokens.kt"
            if css_bytes is not None:
                css_out.write_bytes(css_bytes)
            if kt_bytes is not None:
                kt_out.write_bytes(kt_bytes)
            colors_out = d / "ziphap_view_colors.xml"
            colors_out.write_text("stale" if stale_colors else gen.view_colors(SAMPLE), encoding="utf-8")
            saved = (gen.SOURCE, gen.CSS_OUT, gen.KT_OUT, gen.ROOT, gen.COLORS_OUT)
            gen.SOURCE, gen.CSS_OUT, gen.KT_OUT, gen.ROOT, gen.COLORS_OUT = tokens, css_out, kt_out, d, colors_out
            try:
                return gen.main(["--check"])
            finally:
                gen.SOURCE, gen.CSS_OUT, gen.KT_OUT, gen.ROOT, gen.COLORS_OUT = saved

    def setUp(self):
        css, kt = gen.generate(SAMPLE)
        self.css, self.kt = css.encode(), kt.encode()

    def test_check_rejects_stale_view_colors(self):
        self.assertEqual(self.run_check(self.css, self.kt, stale_colors=True), 1)

    def test_check_passes_when_current(self):
        self.assertEqual(self.run_check(self.css, self.kt), 0)

    def test_check_accepts_crlf_checkout(self):
        self.assertEqual(self.run_check(self.css.replace(b"\n", b"\r\n"), self.kt.replace(b"\n", b"\r\n")), 0)

    def test_check_fails_when_stale(self):
        self.assertEqual(self.run_check(self.css + b"/* edited */\n", self.kt), 1)

    def test_check_fails_when_missing(self):
        self.assertEqual(self.run_check(None, self.kt), 1)


if __name__ == "__main__":
    unittest.main()
