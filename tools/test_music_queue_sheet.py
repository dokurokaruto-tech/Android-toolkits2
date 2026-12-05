"""Regression guards for Playing Next tap responsiveness in MusicQueueSheet.

Run: python -m unittest tools/test_music_queue_sheet.py
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/java/com/example/kennys_dokidoki_wallpaper'


def read(path):
    return (SOURCE / path).read_text(encoding='utf-8')


def block(text, start_marker, end_marker):
    start = text.index(start_marker)
    return text[start:text.index(end_marker, start)]


class MusicQueueSheetTapStabilityTest(unittest.TestCase):
    """Playing Next の再生位置更新による不要な再バインド・タップ抜けを防ぐ検査。"""

    def setUp(self):
        self.sheet = read('MusicQueueSheet.kt')

    def test_submit_uses_update_policy_and_skips_unchanged_notify(self):
        submit = block(self.sheet, 'fun submit(', 'fun moveLocal(')
        self.assertIn('MusicQueueUpdatePolicy.planUpdate(', submit)
        self.assertIn('QueueUpdateKind.NONE', submit)
        self.assertIn('QueueUpdateKind.ACTIVE_ONLY', submit)
        self.assertIn('notifyItemChanged(', submit)

    def test_recycler_disables_change_animations(self):
        self.assertIn('supportsChangeAnimations = false', self.sheet)

    def test_render_guards_header_writes_against_redundant_relayout(self):
        render = block(self.sheet, 'fun renderCurrentView(', 'listButton.setOnClickListener')
        self.assertIn('if (tvListLabel.text?.toString() != labelText)', render)
        self.assertIn('if (tvSubtitle.text?.toString() != subtitleText)', render)

    def test_favorite_list_picker_prepends_all_songs_entry(self):
        builder = block(self.sheet, 'private fun buildPickerEntries(', 'private fun activeSfxLayout(')
        all_pos = builder.index('title = ALL_SONGS_LABEL')
        tag_pos = builder.index('for (tag in snap.favoriteListTags)')
        self.assertLess(all_pos, tag_pos)
        self.assertIn('tracks = allTracks', builder)


if __name__ == '__main__':
    unittest.main()
