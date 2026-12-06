"""Regression guards for QQ Music 4-pole IDW fluid background and Median Cut palette extraction.

Run: python -m unittest tools/test_music_fluid_bg.py
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/java/com/example/kennys_dokidoki_wallpaper'


def read(path):
    return (SOURCE / path).read_text(encoding='utf-8')


class MusicFluidBgParityTest(unittest.TestCase):
    """QQ音楽実測アルゴリズム (Median Cut + HSL スウォッチ選定 + 4極 IDW) の配線検査。"""

    def test_extractor_uses_median_cut_and_hsl_filtering(self):
        extractor = read('MusicColorExtractor.kt')
        self.assertIn('MusicMedianCutQuantizer.quantize(', extractor)
        self.assertIn('MIN_SWATCH_FRACTION', extractor)
        self.assertIn('MIN_HSL_SATURATION', extractor)
        self.assertIn('QQ_TARGET_VALUE', extractor)

    def test_renderer_uses_4_pole_idw_without_exp(self):
        renderer = read('MusicFluidBgRenderer.kt')
        self.assertIn('POLE_EPSILON_RATIO', renderer)
        self.assertIn('1f / (dx2A1[i] + ya1) + 1f / (dx2A2[i] + ya2)', renderer)
        self.assertIn('1f / (dx2B1[i] + yb1) + 1f / (dx2B2[i] + yb2)', renderer)
        self.assertNotIn('kotlin.math.exp', renderer)


if __name__ == '__main__':
    unittest.main()
