"""
ClipSync - entry point of the packaged ClipSync.exe.

One executable carries both programs, because they share the interpreter, the protocol modules and
the rules, and a second build would only duplicate all of that. Started plainly, which is what a
double click does, it opens the settings window. The scheduled task starts it with `--service`, and
then it runs the service and never imports tkinter.

From source, run configurator.py and app/clipsync.py directly; this file only exists for the build,
which compiles it with app/ on the module path (see build.py).
"""
import sys

from clipsync_config import SERVICE_FLAG


def main():
    if SERVICE_FLAG in sys.argv[1:]:
        import clipsync
        clipsync.run()
    else:
        import configurator
        configurator.main()


if __name__ == "__main__":
    main()
