"""
ClipSync - builds the packaged Windows program with Nuitka.

    python build.py [--version X.Y.Z] [--jobs N]

The result is build/ClipSync/, the folder the release zip holds: ClipSync.exe, install.ps1 and
uninstall.ps1, and app/ with the program and the runtime it needs. The ClipSync.exe at the top is
starter.c, which starts app/ClipSync.exe; see there for why. CI runs this same script, so a local
build is the release build.

Standalone, not onefile. The service runs from logon to shutdown, and a onefile binary unpacks
itself into %TEMP% on every start, which is slower, draws more antivirus attention, and would put
config.json in the throwaway folder, since clipsync_config resolves it from its own __file__.

Needs Nuitka and the runtime packages in the Python that runs it, and MSVC's cl on PATH for the
starter (a Developer Command Prompt, or ilammy/msvc-dev-cmd in CI):

    python -m pip install -U -r requirements.txt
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
        # The Sun Valley theme is Tcl and images, read at run time; Nuitka copies only code unless told.
        "--include-package-data=sv_ttk",
        # The icon twice: in the executable for Explorer and the taskbar, and as a file the settings
        # window sets on itself and its dialogs. clipsync.ico is made by gen_icon.py.
        "--windows-icon-from-ico={}".format(os.path.join(HERE, "clipsync.ico")),
        "--include-data-files={}=clipsync.ico".format(os.path.join(HERE, "clipsync.ico")),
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
    os.makedirs(DIST)
    os.replace(os.path.join(OUT, "launcher.dist"), os.path.join(DIST, "app"))

    # The starter, with no C runtime: start() is its entry point, see starter.c. Its icon comes from
    # starter.rc, compiled by rc in this folder so the relative icon path resolves.
    objects = os.path.join(OUT, "starter")
    os.makedirs(objects, exist_ok=True)
    resource = os.path.join(objects, "starter.res")
    subprocess.run(["rc", "/nologo", "/fo", resource, "starter.rc"], cwd=HERE, check=True)
    subprocess.run(["cl", "/nologo", "/O1", "/GS-", "/W4", "/WX", "/Fo" + objects + os.sep,
                    os.path.join(HERE, "starter.c"), resource, "/link", "/SUBSYSTEM:WINDOWS",
                    "/ENTRY:start", "/NODEFAULTLIB", "kernel32.lib", "user32.lib",
                    "/OUT:" + os.path.join(DIST, EXE)],
                   check=True)

    for name in ("install.ps1", "uninstall.ps1"):
        shutil.copy2(os.path.join(HERE, name), DIST)
    shutil.copy2(os.path.join(HERE, "stop-service.ps1"), os.path.join(DIST, "app"))
    print("{}: {:.1f} MB".format(DIST, folder_size(DIST) / 1e6))


if __name__ == "__main__":
    main()
