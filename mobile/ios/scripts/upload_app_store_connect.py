"""Upload the verified iOS IPA from this workflow job to App Store Connect."""

import os
from pathlib import Path
import re
import signal
import sys
import tempfile

from signed_build import BuildError, decode_secret, handle_termination, require, run_tool, take_secret


def main():
    os.umask(0o077)
    ipa = Path(os.environ.get("VERIFIED_IPA_PATH", ""))
    version = os.environ.get("VERIFIED_IPA_VERSION", "")
    build = os.environ.get("VERIFIED_IPA_BUILD_NUMBER", "")
    require(ipa.is_absolute() and ipa.suffix == ".ipa" and ipa.is_file(),
            "The signing step did not provide a verified IPA file.")
    require(re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", version) and re.fullmatch(r"[1-9][0-9]*", build),
            "The signing step did not provide a valid IPA version and build number.")
    print(f"Uploading version {version} (build {build}) to App Store Connect.", flush=True)

    key_id = take_secret("ASC_API_KEY_ID")
    issuer_id = take_secret("ASC_API_ISSUER_ID")
    key_data = decode_secret("ASC_API_PRIVATE_KEY_BASE64", take_secret("ASC_API_PRIVATE_KEY_BASE64")).strip()
    require(re.fullmatch(r"[A-Za-z0-9]+", key_id), "ASC_API_KEY_ID must be alphanumeric.")
    require(re.fullmatch(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", issuer_id),
            "ASC_API_ISSUER_ID must be a UUID.")
    require(key_data.startswith(b"-----BEGIN PRIVATE KEY-----") and key_data.endswith(b"-----END PRIVATE KEY-----"),
            "ASC_API_PRIVATE_KEY_BASE64 must encode the App Store Connect .p8 private key.")

    help_text = run_tool("Check the selected Xcode altool", "xcrun", "altool", "--help",
                         capture=True, include_stderr=True)
    require(b"--upload-app" in help_text, "The selected Xcode altool does not list --upload-app.")

    with tempfile.TemporaryDirectory(prefix="penguin-asc-key-", dir=os.environ["RUNNER_TEMP"]) as directory:
        key_path = Path(directory) / f"AuthKey_{key_id}.p8"
        key_path.write_bytes(key_data + b"\n")
        # altool can report a failure in its output even when it exits with status 0.
        output = run_tool("Upload to App Store Connect with altool", "xcrun", "altool", "--upload-app",
                          "-f", ipa, "-t", "ios", "--apiKey", key_id, "--apiIssuer", issuer_id,
                          cwd=directory, env={**os.environ, "API_PRIVATE_KEYS_DIR": directory},
                          capture=True, include_stderr=True)

    # Check the final summary and keep the raw output out of the workflow log.
    summaries = re.findall(rb"(?m)^[ \t]*UPLOAD (FAILED|SUCCEEDED)\b", output)
    if summaries:
        require(summaries[-1] == b"SUCCEEDED", "altool reported that the upload failed.")
    else:
        raise BuildError("altool did not confirm upload success. Check App Store Connect before retrying.")

    print("Upload accepted by Apple. Confirm processing and manage distribution in App Store Connect.")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, handle_termination)
    try:
        main()
    except BuildError as error:
        sys.exit(f"App Store Connect upload failed: {error}")
    except OSError as error:
        sys.exit(f"App Store Connect upload failed during runner file I/O (OS error {error.errno}).")
    except KeyboardInterrupt:
        sys.exit("App Store Connect upload interrupted.")
