"""
ClipSync - builds the packaged Windows program with Nuitka.

    python build.py [--version X.Y.Z] [--jobs N]

The result is build/ClipSync/: ClipSync.exe, the runtime it needs, install.ps1 and uninstall.ps1, the
folder the release zip holds. CI runs this same script, so a local build is the release build.

Standalone, not onefile. The service runs from logon to shutdown, and a onefile binary unpacks
itself into %TEMP% on every start, which is slower, draws more antivirus attention, and would put
config.json in the throwaway folder, since clipsync_config resolves it from its own __file__.

Needs Nuitka and the runtime packages in the Python that runs it:

    python -m pip install -r requirements.txt
"""
import argparse
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "build")
DIST = os.path.join(OUT, "ClipSync")
EXE = "ClipSync.exe"


def folder_size(path: str) -> int:
    return sum(os.path.getsize(os.path.join(d, f)) for d, _, files in os.walk(path) for f in files)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", default="0.0.0", help="X.Y.Z, written into the file properties")
    # Nuitka compiles one C file per module in parallel, and with LTO the link step holds the whole
    # program at once, so memory rather than cores is what runs out first on a busy machine.
    parser.add_argument("--jobs", type=int, default=max(1, (os.cpu_count() or 2) // 2))
    args = parser.parse_args()

    # The service modules live in app/, which configurator.py adds to sys.path at run time. Nuitka
    # cannot see that, so it is told the same thing through PYTHONPATH and follows the imports itself.
    env = dict(os.environ)
    env["PYTHONPATH"] = os.pathsep.join(filter(None, [os.path.join(HERE, "app"), env.get("PYTHONPATH")]))

    nuitka = [
        sys.executable, "-m", "nuitka",
        "--standalone",
        "--windows-console-mode=disable",
        "--enable-plugin=tk-inter",
        "--lto=yes",
        # -OO drops asserts and docstrings; nothing here reads either at run time.
        "--python-flag=-OO",
        # Standard library that only optional imports reach: shutil tries the compressors and asyncio
        # tries ssl, and both carry on without them. Left out, they take their DLLs with them.
        "--nofollow-import-to=" + ",".join([
            "ssl", "lzma", "bz2", "compression.zstd", "decimal", "_pydecimal", "xml",
            "multiprocessing", "concurrent.futures.process"]),
        "--jobs={}".format(args.jobs),
        "--assume-yes-for-downloads",
        "--remove-output",
        "--output-dir={}".format(OUT),
        "--output-filename={}".format(EXE),
        "--product-name=ClipSync",
        "--file-description=ClipSync",
        "--product-version={}".format(args.version),
        "--file-version={}".format(args.version),
        os.path.join(HERE, "launcher.py"),
    ]
    subprocess.run(nuitka, env=env, check=True)

    shutil.rmtree(DIST, ignore_errors=True)
    os.replace(os.path.join(OUT, "launcher.dist"), DIST)

    # GNU strip from MinGW, which the GitHub Windows runners carry on PATH. A machine without it
    # still gets a working build, just a larger one, so its absence is reported rather than fatal.
    strip = shutil.which("strip")
    exe = os.path.join(DIST, EXE)
    if strip:
        before = os.path.getsize(exe)
        subprocess.run([strip, exe], check=True)
        print("strip: {} -> {} bytes".format(before, os.path.getsize(exe)))
    else:
        print("strip: not on PATH, {} left as built".format(EXE))

    for name in ("install.ps1", "uninstall.ps1"):
        shutil.copy2(os.path.join(HERE, name), DIST)
    print("{}: {:.1f} MB".format(DIST, folder_size(DIST) / 1e6))


if __name__ == "__main__":
    main()
