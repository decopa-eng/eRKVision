"""Prepare a chapter-only disposable Jellyfin fixture, never a real server."""
import hashlib
import os
from pathlib import Path
import sys


def git_blob(text):
    data = text.encode("utf-8")
    return hashlib.sha1(b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()


def prepare(setup, configure):
    if git_blob(setup) != "54e6146456874c93c090f3260df7ea965656f3d4":
        raise ValueError("Unexpected upstream setup.sh")
    if git_blob(configure) != "764f4fdc475e547dafb66cf05abc4b72f554c9da":
        raise ValueError("Unexpected upstream configure.py")
    media = setup.index("# --- media ---")
    chapters = setup.index("# --- a series with chapters (chapters on the episode")
    next_section = setup.index("# --- a movie with image subtitles", chapters)
    container = setup.index("# --- container ", next_section)
    if not media < chapters < next_section < container:
        raise ValueError("Unexpected fixture sections")
    setup = setup[:media] + setup[chapters:next_section] + setup[container:]
    # Never expose a public tunnel or persist an automatic container restart.
    start = setup.index("  https)\n")
    end = setup.index("  *)", start)
    setup = setup[:start] + '  https) echo "Public tunnels are disabled for CI" >&2; exit 1 ;;\n' + setup[end:]
    old = 'docker run -d --name "$NAME" --restart unless-stopped -p "$PORT:8096"'
    if setup.count(old) != 1:
        raise ValueError("Unexpected server launch")
    setup = setup.replace(old, 'docker run -d --name "$NAME" -p "127.0.0.1:$PORT:8096"')
    removed = ("Movies", "Real Movies", "Real Shows", "Big Movies", "Home Videos", "Music Videos")
    lines = configure.splitlines(keepends=True)
    for name in removed:
        matches = [line for line in lines if f'add_library(existing, "{name}",' in line]
        if len(matches) != 1:
            raise ValueError(f"Unexpected library: {name}")
        lines.remove(matches[0])
    configure = "".join(lines)
    if configure.count("    add_library(existing, ") != 1 or 'add_library(existing, "Shows", "tvshows", "/media/shows"' not in configure:
        raise ValueError("Expected only the synthetic Shows library")
    if '"EnableAutomaticPortMapping": False' not in configure:
        raise ValueError("Automatic port mapping is not disabled")
    return setup, configure


def main():
    if os.environ.get("CI") != "true" or len(sys.argv) != 2:
        raise SystemExit("Usage: CI=true prepare-jellyfin-chapter-fixture.py <disposable fixture copy>")
    root = Path(sys.argv[1]).resolve()
    cwd = Path.cwd().resolve()
    if root == cwd or not root.is_relative_to(cwd):
        raise SystemExit("Fixture must be a dedicated child directory")
    paths = [root / "setup.sh", root / "configure.py"]
    if any(p.is_symlink() or not p.is_file() for p in paths):
        raise SystemExit("Expected two regular copied fixture files")
    setup, configure = prepare(*(p.read_text(encoding="utf-8") for p in paths))
    paths[0].write_text(setup, encoding="utf-8")
    paths[1].write_text(configure, encoding="utf-8")
    print("Prepared chapter-only synthetic Shows fixture; loopback host port; public tunnels disabled.")


if __name__ == "__main__":
    main()
