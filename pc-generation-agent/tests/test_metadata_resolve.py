from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from generation_agent.config import AgentConfig
from generation_agent.service import GenerationService


class MetadataResolveTest(unittest.TestCase):
    def test_resolves_tags_from_sidecar_and_database(self) -> None:
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            root = Path(tmp)
            config = AgentConfig(
                root=root,
                listen_host="127.0.0.1",
                listen_port=0,
                sd_base_url="http://127.0.0.1:7860",
                output_dir=root / "generated",
                thumbnail_dir=root / "thumbs",
                mobile_thumbnail_dir=root / "mobile_thumbs",
                progressive_tile_dir=root / "tiles",
                checkpoint_dir=root / "checkpoints",
                lora_dir=root / "loras",
                database_path=root / "state" / "agent.sqlite3",
                api_key="",
                legacy_api_url="",
                request_timeout_seconds=10,
                retry_count=0,
            )
            service = GenerationService(config)
            try:
                # 1. Write a sidecar metadata file
                meta_dir = config.database_path.parent / "metadata" / "2026-10-20"
                meta_dir.mkdir(parents=True, exist_ok=True)
                (meta_dir / "GEN_0001.png.json").write_text(
                    json.dumps({
                        "tags": ["キャラA", "夜"],
                        "card_states": {"card_1": 2},
                    }, ensure_ascii=False),
                    encoding="utf-8",
                )

                # 2. Insert a completed SQLite task without sidecar
                job, _ = service.database.create_job(
                    "job1",
                    "req1",
                    [{"prompt": "test", "_agent_tags": ["キャラB", "レース場"]}],
                )
                service.database.finish_task(job["id"], 0, "image/2026-11-03/GEN_0002.png")

                res = service.resolve_library_metadata([
                    "2026-10-20/GEN_0001.png",
                    "GEN_0002.png",
                    "UNKNOWN.png",
                ])

                self.assertIn("2026-10-20/GEN_0001.png", res["matched"])
                self.assertEqual(res["matched"]["2026-10-20/GEN_0001.png"]["tags"], ["キャラA", "夜"])
                self.assertIn("GEN_0002.png", res["matched"])
                self.assertEqual(res["matched"]["GEN_0002.png"]["tags"], ["キャラB", "レース場"])
                self.assertNotIn("UNKNOWN.png", res["matched"])
                self.assertEqual(set(res["all_known_tags"]), {"キャラA", "夜", "キャラB", "レース場"})
            finally:
                service.library_index.close()
                service.database.close()


if __name__ == "__main__":
    unittest.main()
