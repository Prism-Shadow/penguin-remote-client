"""Verify resources in an unsigned iOS Simulator app bundle."""

import sys
from pathlib import Path

from signed_build import BuildError, verify_connection_illustrations, verify_privacy_manifest


def main():
    if len(sys.argv) != 2:
        raise BuildError("Pass the built PenguinRemote.app path.")
    app = Path(sys.argv[1])
    if not app.is_dir() or app.suffix != ".app":
        raise BuildError("The simulator build output must be a PenguinRemote.app bundle.")
    verify_privacy_manifest(app, artifact="unsigned simulator app bundle")
    verify_connection_illustrations(app)


if __name__ == "__main__":
    try:
        main()
    except BuildError as error:
        raise SystemExit(str(error)) from None
