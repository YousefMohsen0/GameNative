#!/usr/bin/env python3
"""Serves this PC's game saves to GameNative on the phone. Standard library only.

    python pc_sync_server.py add KEY "Game name" "%APPDATA%\\Studio\\Game"
    python pc_sync_server.py phone KEY http://192.168.1.10:47800 [http://100.x.y.z:47800]
    python pc_sync_server.py serve

Saves stay where the game puts them. Every file the phone replaces is copied to backups/ first.
"""
import argparse
import hashlib
import hmac
import json
import os
import secrets
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

PLACEHOLDERS = ("%APPDATA%", "%LOCALAPPDATA%", "%LOCALLOW%", "%DOCUMENTS%", "%SAVEDGAMES%",
                "%USERPROFILE%", "%GAME%")
MAX_FILE = 256 * 1024 * 1024
DEFAULT_CONFIG = Path(__file__).with_name("pc_sync.json")


def load(path):
    if path.exists():
        return json.loads(path.read_text(encoding="utf-8-sig"))
    return {"token": secrets.token_urlsafe(24), "port": 47800, "games": {}}


def store(path, config):
    path.write_text(json.dumps(config, indent=2), encoding="utf-8")


def windows_folder(value_name, fallback):
    """Documents and Saved Games can be moved (OneDrive does this), so ask Windows."""
    try:
        import winreg
        key = r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key) as handle:
            return Path(os.path.expandvars(winreg.QueryValueEx(handle, value_name)[0]))
    except (ImportError, OSError):
        return fallback


def local_root(game):
    home = Path.home()
    folders = {
        "%APPDATA%": Path(os.environ.get("APPDATA", home / "AppData" / "Roaming")),
        "%LOCALAPPDATA%": Path(os.environ.get("LOCALAPPDATA", home / "AppData" / "Local")),
        "%LOCALLOW%": home / "AppData" / "LocalLow",
        "%DOCUMENTS%": windows_folder("Personal", home / "Documents"),
        "%SAVEDGAMES%": windows_folder("{4C5C32FF-BB9D-43B0-B5B4-2D72E54EAAA4}", home / "Saved Games"),
        "%USERPROFILE%": home,
    }
    if game.get("game_dir"):
        folders["%GAME%"] = Path(game["game_dir"])
    head, *rest = game["save_path"].replace("\\", "/").split("/")
    if head.upper() not in folders:
        raise ValueError(f"save path must start with one of {', '.join(PLACEHOLDERS)}")
    return folders[head.upper()].joinpath(*[part for part in rest if part])


def safe_file(root, relative):
    parts = relative.split("/")
    if not relative or "\\" in relative or ":" in relative or any(p in ("", ".", "..") for p in parts):
        raise ValueError("bad path")
    target = root.joinpath(*parts)
    if not target.resolve().is_relative_to(root.resolve()):
        raise ValueError("path leaves the save folder")
    return target


def digest(path):
    hasher = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def list_files(root):
    if not root.is_dir():
        return []
    files = []
    for path in sorted(root.rglob("*")):
        if path.is_file() and not path.name.endswith(".pcsync-tmp"):
            relative = path.relative_to(root).as_posix()
            files.append({"path": relative, "size": path.stat().st_size, "sha256": digest(path)})
    return files


class Handler(BaseHTTPRequestHandler):
    config_path = DEFAULT_CONFIG
    backup_dir = Path(__file__).with_name("backups")

    def reply(self, status, body, content_type="application/json"):
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def route(self):
        """Returns (key, root, file path or None), or None after replying with the error."""
        config = load(self.config_path)
        sent = self.headers.get("Authorization", "")
        if not hmac.compare_digest(sent.encode(), f"Bearer {config['token']}".encode()):
            self.reply(401, {"error": "wrong token"})
            return None
        url = urlsplit(self.path)
        parts = url.path.strip("/").split("/")
        if len(parts) not in (3, 4) or parts[:2] != ["v1", "games"] or parts[2] not in config["games"]:
            self.reply(404, {"error": "unknown game"})
            return None
        game = config["games"][parts[2]]
        root = local_root(game)
        if len(parts) == 3:
            return parts[2], root, None, game
        if parts[3] != "file":
            self.reply(404, {"error": "unknown address"})
            return None
        relative = parse_qs(url.query).get("path", [""])[0]
        return parts[2], root, safe_file(root, relative), game

    def do_GET(self):
        try:
            routed = self.route()
            if not routed:
                return
            _, root, target, game = routed
            if target is None:
                self.reply(200, {"save_path": game["save_path"], "files": list_files(root)})
            elif target.is_file():
                self.reply(200, target.read_bytes(), "application/octet-stream")
            else:
                self.reply(404, {"error": "no such file"})
        except ValueError as error:
            self.reply(400, {"error": str(error)})
        except OSError as error:
            self.reply(500, {"error": str(error)})

    def do_PUT(self):
        try:
            routed = self.route()
            if not routed:
                return
            key, root, target, _ = routed
            length = int(self.headers.get("Content-Length", "-1"))
            if target is None or not 0 <= length <= MAX_FILE:
                return self.reply(400, {"error": "bad upload"})
            data = self.rfile.read(length)
            if len(data) != length or hashlib.sha256(data).hexdigest() != self.headers.get("X-Sha256"):
                return self.reply(400, {"error": "upload was cut off"})
            # X-Base is what the phone believes the PC has now. A mismatch means the PC changed meanwhile.
            current = digest(target) if target.is_file() else ""
            if current != self.headers.get("X-Base", ""):
                return self.reply(409, {"error": "file changed on the PC"})
            if current:
                stamp = time.strftime("%Y%m%d-%H%M%S")
                backup = safe_file(self.backup_dir / key / stamp, target.relative_to(root).as_posix())
                backup.parent.mkdir(parents=True, exist_ok=True)
                if not backup.exists():
                    backup.write_bytes(target.read_bytes())
            target.parent.mkdir(parents=True, exist_ok=True)
            handle, temporary = tempfile.mkstemp(dir=target.parent, suffix=".pcsync-tmp")
            with os.fdopen(handle, "wb") as out:
                out.write(data)
            os.replace(temporary, target)
            self.reply(200, {"ok": True})
        except ValueError as error:
            self.reply(400, {"error": str(error)})
        except OSError as error:
            self.reply(500, {"error": str(error)})


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG)
    commands = parser.add_subparsers(dest="command", required=True)
    add = commands.add_parser("add", help="add a game")
    add.add_argument("key")
    add.add_argument("name")
    add.add_argument("save_path", help="for example %%APPDATA%%\\Studio\\Game")
    add.add_argument("--game-dir", help="game install folder, needed for %%GAME%% paths")
    phone = commands.add_parser("phone", help="write the pcsync.json to copy into the game folder on the phone")
    phone.add_argument("key")
    phone.add_argument("urls", nargs="+")
    commands.add_parser("serve", help="run the server")
    args = parser.parse_args(argv)
    config = load(args.config)

    if args.command == "add":
        if not args.key.replace("-", "").replace("_", "").isalnum():
            parser.error("key may only use letters, digits, - and _")
        game = {"name": args.name, "save_path": args.save_path}
        if args.game_dir:
            game["game_dir"] = args.game_dir
        try:
            root = local_root(game)
        except ValueError as error:
            parser.error(str(error))
        config["games"][args.key] = game
        store(args.config, config)
        print(f"Added {args.name}: {root} ({len(list_files(root))} files found)")
    elif args.command == "phone":
        if args.key not in config["games"]:
            parser.error("add the game first")
        store(args.config, config)
        out = Path("pcsync.json")
        out.write_text(json.dumps({"urls": args.urls, "token": config["token"], "game": args.key}, indent=2))
        print(f"Wrote {out.resolve()}. Copy it into the game's folder on the phone.")
    else:
        store(args.config, config)
        Handler.config_path = args.config
        server = ThreadingHTTPServer(("0.0.0.0", config["port"]), Handler)
        print(f"Serving {len(config['games'])} game(s) on port {config['port']}. Ctrl+C stops it.")
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    sys.exit(main())
