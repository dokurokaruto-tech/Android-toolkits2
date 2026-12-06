"""Tests for PC jacket_matcher.py and Android Drive diff sync wiring.

Run: python -m unittest tools/test_music_drive_diff.py
"""
import io
from pathlib import Path
import sys
import unittest

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/java/com/example/kennys_dokidoki_wallpaper'
sys.path.insert(0, str(ROOT / 'jacket-manager'))
import jacket_matcher


class JacketMatcherLogicTest(unittest.TestCase):
    """PC 側ジャケット管理ツールの分類・リサイズ・パス設定検査。"""

    def test_default_music_dir_matches_drive_path(self):
        self.assertEqual(
            jacket_matcher.DEFAULT_MUSIC_DIR,
            r'D:\Drive\My digital record\LunarTune music data'
        )

    def test_classifies_missing_low_res_and_ok(self):
        self.assertEqual(jacket_matcher.classify_art_status(0, 0), 'missing')
        self.assertEqual(jacket_matcher.classify_art_status(150, 150), 'low_res')
        self.assertEqual(jacket_matcher.classify_art_status(299, 299), 'low_res')
        self.assertEqual(jacket_matcher.classify_art_status(500, 500), 'ok')

    def test_build_cover_jpegs_produces_500_and_150_squares(self):
        buf = io.BytesIO()
        Image.new('RGB', (800, 600), (180, 90, 120)).save(buf, format='PNG')
        large_bytes, small_bytes, size = jacket_matcher.build_cover_jpegs(buf.getvalue())
        self.assertEqual(size, (500, 500))
        with Image.open(io.BytesIO(large_bytes)) as im_l:
            self.assertEqual(im_l.size, (500, 500))
        with Image.open(io.BytesIO(small_bytes)) as im_s:
            self.assertEqual(im_s.size, (150, 150))


class AndroidDriveDiffSyncWiringTest(unittest.TestCase):
    """Android 側 Drive 差分検知・視覚プレビュー・反映の配線検査。"""

    def test_drive_client_fetches_md5_and_size(self):
        client = (SOURCE / 'GoogleDriveClient.kt').read_text(encoding='utf-8')
        self.assertIn('fun listFolderFileMetaDirect(', client)
        self.assertIn('files(id,name,md5Checksum,size)', client)

    def test_diff_sync_compares_md5_and_preserves_user_fields(self):
        sync = (SOURCE / 'MusicDriveDiffSync.kt').read_text(encoding='utf-8')
        self.assertIn('hasByteDiff(', sync)
        self.assertIn('item.track.copy(', sync)
        self.assertIn('MusicPlayerController.syncLibrary(', sync)

    def test_music_activity_exposes_check_drive_updates_menu(self):
        activity = (SOURCE / 'MusicActivity.kt').read_text(encoding='utf-8')
        self.assertIn('Artwork Manager', activity)
        self.assertIn('MusicCoverManagerSheet.show(this)', activity)
        self.assertIn('Check Drive Updates', activity)
        self.assertIn('MusicDriveDiffDialog.show(this)', activity)

    def test_drive_diff_supports_phone_to_drive_overwrite(self):
        sync = (SOURCE / 'MusicDriveDiffSync.kt').read_text(encoding='utf-8')
        dialog = (SOURCE / 'MusicDriveDiffDialog.kt').read_text(encoding='utf-8')
        self.assertIn('suspend fun uploadSelectedToDrive(', sync)
        self.assertIn('MusicTrackEditor.overwriteOnDrive(', sync)
        self.assertIn('uploadSelectedToDrive(', dialog)

    def test_hash_cache_used_across_sync_editor_and_downloader(self):
        sync = (SOURCE / 'MusicDriveDiffSync.kt').read_text(encoding='utf-8')
        editor = (SOURCE / 'MusicTrackEditor.kt').read_text(encoding='utf-8')
        downloader = (SOURCE / 'MusicDownloadManager.kt').read_text(encoding='utf-8')
        self.assertIn('MusicFileHashCache.getOrComputeMd5(', sync)
        self.assertIn('MusicFileHashCache.flushIfDirty(', sync)
        self.assertIn('Semaphore(HASH_PARALLELISM)', sync)
        self.assertIn('MusicFileHashCache.recordFileHash(', editor)
        self.assertIn('MusicFileHashCache.recordFileHash(', downloader)

    def test_artwork_manager_displays_high_res_grid_and_selected_resolution(self):
        sheet = (SOURCE / 'MusicCoverManagerSheet.kt').read_text(encoding='utf-8')
        self.assertIn('.load(item.imageUrl)', sheet)
        self.assertNotIn('.load(item.thumbUrl)', sheet)
        self.assertIn('Target.SIZE_ORIGINAL', sheet)
        self.assertIn('${resource.width}×${resource.height}', sheet)
        self.assertIn('fun showForTrack(', sheet)

    def test_song_info_hero_artwork_opens_menu_without_change_label(self):
        detail = (SOURCE / 'MusicTrackDetailActivity.kt').read_text(encoding='utf-8')
        self.assertNotIn('"Change Artwork"', detail)
        self.assertIn('setOnClickListener { showArtworkMenu() }', detail)
        self.assertIn('MusicCoverManagerSheet.showForTrack(', detail)
        self.assertIn('coverPicker.launch("image/*")', detail)

    def test_metadata_reader_preserves_600px_artwork_without_halving(self):
        reader = (SOURCE / 'MusicMetadataReader.kt').read_text(encoding='utf-8')
        self.assertIn('ART_MAX_DIMENSION = 600', reader)
        self.assertIn('maxSide / (sampleSize * 2) >= ART_MAX_DIMENSION', reader)
        self.assertIn('scaleDownToMax(', reader)


if __name__ == '__main__':
    unittest.main()
