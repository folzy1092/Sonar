"""Локальная проверка и восстановление резервной копии на отдельной машине."""

from __future__ import annotations

import argparse
import json
import os
import sys
from dataclasses import asdict
from pathlib import Path

from .backup_archive import BackupError, verify_restore
from .backup_store import BackupStore, LocalBackupStore, BackupStoreError
from .config import SERVER_DIR


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Проверка резервных копий Sonar")
    commands = parser.add_subparsers(dest="command", required=True)
    verify = commands.add_parser("verify", help="Проверить копию локально (с расшифровкой age при необходимости)")
    verify.add_argument("--output", type=Path, help="Сохранить проверенное восстановление в новый каталог")
    mark = commands.add_parser("mark-verified", help="Проверить локально, сверить сохраненную копию и поставить отметку")
    mark.add_argument("--remote", default=os.environ.get("SONAR_BACKUP_REMOTE"))
    mark.add_argument("--local-dir", type=Path, default=Path(os.environ.get("SONAR_DATA_DIR") or SERVER_DIR / "data") / ".sonar-backups")
    mark.add_argument("--rclone-config", type=Path, default=os.environ.get("SONAR_BACKUP_RCLONE_CONFIG") or None)
    for command in (verify, mark):
        command.add_argument("archive", type=Path)
        command.add_argument("--identity", type=Path, help="Файл закрытых ключей age (обязателен для .age)")
    args = parser.parse_args(argv)

    try:
        if args.command == "verify":
            metadata = verify_restore(args.archive, args.identity, output=args.output)
        else:
            store = (LocalBackupStore(args.local_dir) if args.remote == "local"
                     else BackupStore(args.remote or "", args.rclone_config))
            metadata = verify_restore(args.archive, args.identity, output=None)
            store.mark_verified(args.archive, expected_sha256=metadata.archive_sha256, duration_s=metadata.duration_s)
    except BackupError as error:
        print(f"Не удалось проверить копию ({error.code})", file=sys.stderr)
        return 1
    except BackupStoreError as error:
        print(str(error), file=sys.stderr)
        return 1
    except OSError:
        print("Не удалось прочитать или записать файл проверки", file=sys.stderr)
        return 1
    print(json.dumps({**asdict(metadata), "verified_marker": args.command == "mark-verified"}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
