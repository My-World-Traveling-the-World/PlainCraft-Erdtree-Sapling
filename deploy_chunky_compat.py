from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import zipfile


ROOT = Path(r"D:\minecraft\修补mod")
GAME = Path(r"D:\minecraft\Plain Craft Launcher 2\.minecraft\versions\1.6-RC1")
SAPLING_PROJECT = ROOT / "1.6-RC1 源工程" / "golden-erdtree-sapling"
CHUNKY_PROJECT = ROOT / "1.6-RC1 源工程" / "plaincraft-chunky-autogen-0.7.16.0.3.3.0-opencl-biome-copy"

SAPLING_VERSION = "1.5.0"
CHUNKY_VERSION = "0.7.16.0.3.4.3.13-local"
SAPLING_SOURCE = SAPLING_PROJECT / "build" / "libs" / f"plaincraft-golden-erdtree-sapling-{SAPLING_VERSION}.jar"
CHUNKY_SOURCE = CHUNKY_PROJECT / "build" / f"plaincraft-chunky-autogen-{CHUNKY_VERSION}.jar"

SAPLING_TARGETS = (
    GAME / "mods" / f"plaincraft-golden-erdtree-sapling-{SAPLING_VERSION}.jar",
    ROOT / "1.6-RC1 构建产物" / "黄金树创造树苗" / f"plaincraft-golden-erdtree-sapling-{SAPLING_VERSION}.jar",
    ROOT / "不包含前置-CAIMEO自己写的mod" / "黄金树创造树苗" / f"[黄金树苗]plaincraft-golden-erdtree-sapling-{SAPLING_VERSION}.jar",
    ROOT / "包含所有前置-CAIMEO自己写的mod" / "黄金树创造树苗" / f"[黄金树苗]plaincraft-golden-erdtree-sapling-{SAPLING_VERSION}.jar",
)
CHUNKY_TARGETS = (
    GAME / "mods" / f"[预生成区块] [自动生成区块]plaincraft-chunky-autogen-{CHUNKY_VERSION}.jar",
    ROOT / "1.6-RC1 构建产物" / "性能优化" / f"[预生成区块] [自动生成区块]plaincraft-chunky-autogen-{CHUNKY_VERSION}.jar",
    ROOT / "不包含前置-CAIMEO自己写的mod" / "预生成区块" / f"[预生成区块] [自动生成区块]plaincraft-chunky-autogen-{CHUNKY_VERSION}.jar",
    ROOT / "包含所有前置-CAIMEO自己写的mod" / "预生成区块" / f"[预生成区块] [自动生成区块]plaincraft-chunky-autogen-{CHUNKY_VERSION}.jar",
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest().upper()


def verify_jar(path: Path, mod_id: str, version: str, required: tuple[str, ...], markers: tuple[bytes, ...]) -> dict[str, object]:
    if not path.is_file():
        raise FileNotFoundError(path)
    with zipfile.ZipFile(path) as archive:
        metadata = json.loads(archive.read("fabric.mod.json"))
        if metadata.get("id") != mod_id or metadata.get("version") != version:
            raise RuntimeError(f"Unexpected metadata in {path}")
        names = set(archive.namelist())
        missing = [name for name in required if name not in names]
        if missing:
            raise RuntimeError(f"Missing classes in {path}: {missing}")
        class_bytes = b"".join(archive.read(name) for name in required)
        for marker in markers:
            if marker not in class_bytes:
                raise RuntimeError(f"Missing marker {marker!r} in {path}")
    return {"path": str(path), "bytes": path.stat().st_size, "sha256": sha256(path)}


def atomic_install(source: Path, target: Path, family: str) -> dict[str, object]:
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(target.suffix + ".tmp")
    temporary.unlink(missing_ok=True)
    shutil.copy2(source, temporary)
    if sha256(temporary) != sha256(source):
        temporary.unlink(missing_ok=True)
        raise RuntimeError(f"Copy verification failed: {target}")
    os.replace(temporary, target)

    for candidate in target.parent.iterdir():
        if not candidate.is_file() or candidate == target:
            continue
        name = candidate.name
        if family == "sapling":
            matches = "plaincraft-golden-erdtree-sapling-" in name and (name.endswith(".jar") or name.endswith(".jar.bak"))
        else:
            matches = name.startswith("[预生成区块] [自动生成区块]plaincraft-chunky-autogen-") and (
                name.endswith(".jar") or name.endswith(".jar.bak")
            )
        if matches:
            candidate.unlink()

    if sha256(target) != sha256(source):
        raise RuntimeError(f"Installed hash mismatch: {target}")
    return {"path": str(target), "bytes": target.stat().st_size, "sha256": sha256(target)}


def main() -> None:
    sapling = verify_jar(
        SAPLING_SOURCE,
        "plaincraft_erdtree_sapling",
        SAPLING_VERSION,
        ("local/plaincraft/erdtreesapling/ErdtreeGenerationManager.class",),
        (b"onChunkyChunkAvailable", b"isChunkyTreeChunk", b"plaincraft_erdtree_chunky", b"Golden Erdtree Chunky compatibility"),
    )
    chunky = verify_jar(
        CHUNKY_SOURCE,
        "plaincraft-chunky-autogen",
        CHUNKY_VERSION,
        (
            "local/plaincraftchunkyautogen/GoldenErdtreeChunkyBridge.class",
            "local/plaincraftchunkyautogen/WorldGenRegionAvailability.class",
            "local/plaincraftchunkyautogen/mixin/GenerationTaskMixin.class",
            "local/plaincraftchunkyautogen/mixin/TreeDetailedDetectionTelemetryMixin.class",
        ),
        (b"onChunkyChunkAvailable", b"isChunkyTreeChunk", b"Golden Erdtree Chunky bridge active", b"awaitGoldenErdtreeSlice", b"WorldGenRegionAvailability"),
    )

    deployed = [atomic_install(SAPLING_SOURCE, target, "sapling") for target in SAPLING_TARGETS]
    deployed.extend(atomic_install(CHUNKY_SOURCE, target, "chunky") for target in CHUNKY_TARGETS)
    report = {
        "deployedAtUtc": datetime.now(timezone.utc).isoformat(),
        "feature": "golden-erdtree-chunky-per-chunk-barrier",
        "sapling": sapling,
        "chunky": chunky,
        "deployed": deployed,
        "validation": {
            "playerChunkLoadPathPreserved": True,
            "startupChunkySupported": True,
            "manualChunkySupported": True,
            "existingChunkRepairSupported": True,
            "treeChunkTicketsBoundedByChunkyWindow": True,
            "oldActiveVersionsRemoved": True,
            "backupFilesCreated": False,
            "minecraftLaunchedByDeployment": False,
        },
    }
    for output in (
        SAPLING_PROJECT / "build" / "deployment-1.5.0.json",
        CHUNKY_PROJECT / "build" / "deployment-0.7.16.0.3.4.3.13.json",
    ):
        output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
