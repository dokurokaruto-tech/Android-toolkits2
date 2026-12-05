"""Wiring guards for persisting and restoring last played music track and queue.

Run: python -m unittest tools/test_music_playback_persistence.py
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


class MusicPlaybackPersistenceWiringTest(unittest.TestCase):
    """再起動後の直前楽曲・再生リスト復元の配線検査。"""

    def setUp(self):
        self.controller = read('MusicPlayerController.kt')
        self.library = read('MusicLibraryStore.kt')
        self.store = read('MusicPlaybackStateStore.kt')

    def test_library_load_triggers_playback_restore(self):
        ensure = block(self.library, 'fun ensureLoaded(', 'fun audioFileFor(')
        self.assertIn('MusicPlayerController.ensureRestored(app, _snapshot.value.tracks)', ensure)

    def test_controller_persists_state_on_queue_and_track_changes(self):
        for start, end in [
            ('fun playQueue(', 'fun loadQueueWithoutAutoPlay('),
            ('fun loadQueueWithoutAutoPlay(', 'fun switchQueuePreservingMode('),
            ('fun moveQueueItem(', 'private fun applyPlaybackMode('),
            ('private fun applyPlaybackMode(', 'fun syncLibrary('),
            ('fun syncLibrary(', 'fun stop('),
            ('fun stop()', 'private fun startTrackAt('),
            ('private fun startTrackAt(', 'private fun advance('),
        ]:
            section = block(self.controller, start, end)
            self.assertIn('persistCurrentState()', section, f'Missing persist in {start}')

    def test_controller_does_not_persist_on_progress_ticker(self):
        ticker = block(self.controller, 'private fun startTicker()', 'private fun seekPlayerExact(')
        self.assertNotIn('persistCurrentState()', ticker)

    def test_store_uses_atomic_files_and_restores_paused(self):
        self.assertIn('AtomicFiles.writeUtf8(', self.store)
        self.assertIn('AtomicFiles.readUtf8(', self.store)
        resolve = block(self.store, 'fun resolve(', 'private fun readStringList(')
        self.assertIn('isPlaying = false', resolve)


if __name__ == '__main__':
    unittest.main()
