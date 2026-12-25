"""Build and verify a manually signed iOS IPA on the GitHub-hosted runner."""

import base64
import binascii
from contextlib import ExitStack
from datetime import datetime, timezone
import hashlib
import os
from pathlib import Path
import plistlib
import re
import secrets
import shlex
import signal
import ssl
import subprocess
import sys
import tempfile
from xml.parsers.expat import ExpatError


BUNDLE_ID = "ooo.penguin.remote"
TEAM_ID = "WXSJV23P83"
TEAM_ENTITLEMENT = "com.apple.developer.team-identifier"
APP_ENTITLEMENT = "application-identifier"
MIN_DISTRIBUTION_MAJOR = 26
PRIVACY_DATA_PURPOSES = frozenset({
    "NSPrivacyCollectedDataTypePurposeAppFunctionality",
    "NSPrivacyCollectedDataTypePurposeThirdPartyAdvertising",
    "NSPrivacyCollectedDataTypePurposeDeveloperAdvertising",
    "NSPrivacyCollectedDataTypePurposeAnalytics",
    "NSPrivacyCollectedDataTypePurposeProductPersonalization",
    "NSPrivacyCollectedDataTypePurposeOtherPurposes",
})

PKCS12_DIAGNOSTICS = (
    (rb"mac verification failed", "macOS could not verify the PKCS#12 MAC. Check the password and export format."),
    (rb"unknown format|unable to decode", "macOS could not decode the PKCS#12 format."),
    (rb"user interaction is not allowed|specified keychain could not be found",
     "macOS could not access the temporary signing keychain."),
)
XCODE_DIAGNOSTICS = (
    (rb"no signing certificate|no certificate for team|missing signing certificate|"
     rb"errsecinternalcomponent|unable to build chain to self-signed root",
     "Xcode reported a signing certificate or keychain error."),
    (rb"no profiles for|requires a provisioning profile|"
     rb"provisioning profile[^\r\n]*(?:does not |doesn.t |has expired|is xcode managed)",
     "Xcode reported a provisioning profile error."),
    (rb"unable to find a destination|sdk [^\r\n]* cannot be located|platform [^\r\n]* is not installed",
     "Xcode could not resolve the iOS device destination or SDK."),
    (rb"^[^\r\n]*\.(?:swift|m|mm|c|cc|cpp|h):\d+:\d+:[ \t]*(?:fatal )?error:",
     "Xcode reported a source compilation error."),
)


class BuildError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise BuildError(message)


def run_tool(stage, *args, capture=False, include_stderr=False, cwd=None, env=None, diagnostics=()):
    # Raw tool output can contain signing details. Report only fixed diagnostic messages.
    try:
        result = subprocess.run(
            args, cwd=cwd, env=env, stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE if capture or diagnostics else subprocess.DEVNULL,
            stderr=subprocess.STDOUT if include_stderr or diagnostics else subprocess.DEVNULL,
        )
    except OSError as error:
        raise BuildError(f"{stage} could not start (OS error {error.errno}).") from None
    if result.returncode != 0:
        failure = f"{stage} failed (exit {result.returncode})."
        for pattern, message in diagnostics:
            if re.search(pattern, result.stdout, re.IGNORECASE | re.MULTILINE):
                raise BuildError(f"{failure} {message}")
        raise BuildError(failure)
    return result.stdout if capture else None


def validate_toolchain():
    xcode_output = run_tool("Read the selected Xcode version", "xcodebuild", "-version", capture=True)
    xcode_version = re.search(rb"(?m)^Xcode (([0-9]+)(?:\.[0-9]+)*)\r?$", xcode_output)
    require(xcode_version and int(xcode_version[2]) >= MIN_DISTRIBUTION_MAJOR,
            f"The signing build needs Xcode {MIN_DISTRIBUTION_MAJOR} or later.")
    sdk_output = run_tool("Read the selected iOS device SDK version", "xcrun", "--sdk", "iphoneos",
                          "--show-sdk-version", capture=True).strip()
    sdk_version = re.fullmatch(rb"([0-9]+)(?:\.[0-9]+)*", sdk_output)
    require(sdk_version and int(sdk_version[1]) >= MIN_DISTRIBUTION_MAJOR,
            f"The signing build needs iOS SDK {MIN_DISTRIBUTION_MAJOR} or later.")
    print(f"Xcode {xcode_version[1].decode('ascii')}, iOS device SDK {sdk_output.decode('ascii')}.", flush=True)


def read_build_number():
    build_number = os.environ.get("BUILD_NUMBER", "")
    if os.environ.get("UPLOAD_TO_APP_STORE_CONNECT") == "true":
        require(os.environ.get("GITHUB_REF") == "refs/heads/main",
                "App Store Connect uploads must be dispatched on main.")
        require(build_number, "build_number is required for App Store Connect uploads.")
    if build_number:
        require(re.fullmatch(r"[1-9][0-9]*", build_number), "build_number must be a positive integer.")
    return build_number


def take_secret(name):
    value = os.environ.pop(name, "")
    require(value, f"Missing ios-signing secret {name}.")
    return value


def decode_secret(name, value):
    try:
        return base64.b64decode(value, validate=True)
    except (ValueError, binascii.Error):
        raise BuildError(f"{name} must contain single-line Base64.") from None


def read_plist(data, description):
    try:
        value = plistlib.loads(data)
    except (ValueError, TypeError, OverflowError, ExpatError, plistlib.InvalidFileException):
        raise BuildError(f"{description} is not a valid plist.") from None
    require(isinstance(value, dict), f"{description} must contain a plist dictionary.")
    return value


def verify_privacy_manifest(app, artifact="app bundle"):
    manifest_path = app / "PrivacyInfo.xcprivacy"
    require(manifest_path.is_file(), "The exported app is missing PrivacyInfo.xcprivacy.")
    manifest = read_plist(manifest_path.read_bytes(), "PrivacyInfo.xcprivacy")

    tracking = manifest.get("NSPrivacyTracking")
    require(type(tracking) is bool and tracking is False,
            "PrivacyInfo.xcprivacy must set NSPrivacyTracking to Boolean false.")
    domains = manifest.get("NSPrivacyTrackingDomains")
    require(isinstance(domains, list) and all(isinstance(domain, str) for domain in domains),
            "PrivacyInfo.xcprivacy must contain an array of tracking domains.")
    require(not domains, "The app declares no tracking and must not list tracking domains.")

    accessed = manifest.get("NSPrivacyAccessedAPITypes")
    require(isinstance(accessed, list), "PrivacyInfo.xcprivacy must contain an API declaration array.")
    api_reasons = {}
    for declaration in accessed:
        require(isinstance(declaration, dict), "Each required reason API declaration must be a dictionary.")
        category = declaration.get("NSPrivacyAccessedAPIType")
        reasons = declaration.get("NSPrivacyAccessedAPITypeReasons")
        require(isinstance(category, str) and isinstance(reasons, list)
                and all(isinstance(reason, str) for reason in reasons),
                "Required reason API categories and reasons must use valid string and array types.")
        api_reasons.setdefault(category, set()).update(reasons)
    require(api_reasons == {"NSPrivacyAccessedAPICategoryUserDefaults": {"CA92.1"}},
            "PrivacyInfo.xcprivacy must declare only UserDefaults reason CA92.1 for the APIs this app uses.")

    collected = manifest.get("NSPrivacyCollectedDataTypes")
    require(isinstance(collected, list), "PrivacyInfo.xcprivacy must contain a collected data declaration array.")
    collected_by_type = {}
    for declaration in collected:
        require(isinstance(declaration, dict), "Each collected data declaration must be a dictionary.")
        data_type = declaration.get("NSPrivacyCollectedDataType")
        linked = declaration.get("NSPrivacyCollectedDataTypeLinked")
        data_tracking = declaration.get("NSPrivacyCollectedDataTypeTracking")
        purposes = declaration.get("NSPrivacyCollectedDataTypePurposes")
        require(isinstance(data_type, str) and type(linked) is bool and type(data_tracking) is bool
                and isinstance(purposes, list) and purposes
                and all(isinstance(purpose, str) and purpose in PRIVACY_DATA_PURPOSES for purpose in purposes),
                "Collected data declarations must use valid Apple plist field types.")
        require(data_type not in collected_by_type,
                f"PrivacyInfo.xcprivacy contains a duplicate {data_type} declaration.")
        collected_by_type[data_type] = declaration
    expected_collected = {
        "NSPrivacyCollectedDataTypeDeviceID",
        "NSPrivacyCollectedDataTypeUserID",
        "NSPrivacyCollectedDataTypeEmailAddress",
        "NSPrivacyCollectedDataTypePhoneNumber",
        "NSPrivacyCollectedDataTypeOtherData",
        "NSPrivacyCollectedDataTypeOtherUserContent",
    }
    require(set(collected_by_type) == expected_collected,
            "PrivacyInfo.xcprivacy must declare exactly the user and device data this app collects.")
    for data_type in expected_collected:
        declaration = collected_by_type.get(data_type)
        require(declaration is not None and declaration["NSPrivacyCollectedDataTypeLinked"] is True
                and declaration["NSPrivacyCollectedDataTypeTracking"] is False
                and declaration["NSPrivacyCollectedDataTypePurposes"]
                == ["NSPrivacyCollectedDataTypePurposeAppFunctionality"],
                f"PrivacyInfo.xcprivacy must declare linked, non-tracking {data_type} only for app functionality.")
    print(f"Verified PrivacyInfo.xcprivacy in the {artifact}: plist types, UserDefaults CA92.1, "
          "login contact details, Auth Center password hashes, task titles for completion notifications, "
          "user and device identifiers, and non-tracking app-functionality purposes.", flush=True)


def import_identity(temp, p12, password, cleanup):
    keychain = temp / "build.keychain-db"
    keychain_password = secrets.token_hex(32)
    original_search = shlex.split(run_tool(
        "Read the keychain search list", "security", "list-keychains", "-d", "user", capture=True,
    ).decode())
    run_tool("Create the temporary keychain", "security", "create-keychain",
             "-p", keychain_password, keychain)
    cleanup.callback(run_tool, "Delete the temporary keychain", "security", "delete-keychain", keychain)
    cleanup.callback(run_tool, "Restore the keychain search list",
                     "security", "list-keychains", "-d", "user", "-s", *original_search)
    run_tool("Set the temporary keychain timeout", "security", "set-keychain-settings", "-lut", "3600", keychain)
    run_tool("Unlock the temporary keychain", "security", "unlock-keychain", "-p", keychain_password, keychain)
    run_tool("Add the temporary keychain to the search list",
             "security", "list-keychains", "-d", "user", "-s", keychain, *original_search)
    run_tool("Import the Apple Distribution PKCS#12", "security", "import", p12, "-f", "pkcs12",
             "-k", keychain, "-P", password, "-T", "/usr/bin/codesign", diagnostics=PKCS12_DIAGNOSTICS)
    p12.unlink()
    run_tool("Grant signing access to the imported key", "security", "set-key-partition-list",
             "-S", "apple-tool:,apple:", "-s", "-k", keychain_password, keychain)

    identities = run_tool("Find usable signing identities", "security", "find-identity",
                          "-v", "-p", "codesigning", keychain, capture=True).decode()
    matching_identities = re.findall(
        rf'(?m)^[ \t]*\d+\)[ \t]+([0-9A-Fa-f]{{40}})[ \t]+"Apple Distribution: [^\r\n]*\({TEAM_ID}\)"[ \t]*$',
        identities,
    )
    require(len(matching_identities) == 1,
            "The temporary keychain must contain one usable Apple Distribution identity for the expected team.")
    sha1 = matching_identities[0].upper()
    pem = run_tool("Read certificates from the temporary keychain", "security", "find-certificate",
                   "-a", "-p", keychain, capture=True)
    for block in re.findall(rb"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", pem, re.S):
        certificate = ssl.PEM_cert_to_DER_cert(block.decode("ascii"))
        if hashlib.sha1(certificate).hexdigest().upper() == sha1:
            return sha1, certificate
    raise BuildError("The certificate for the imported signing identity was not found in the temporary keychain.")


def validate_profile(profile, certificate):
    entitlements = profile.get("Entitlements")
    require(isinstance(entitlements, dict), "The profile lacks an Entitlements dictionary.")
    require(profile.get("TeamIdentifier") == [TEAM_ID] and entitlements.get(TEAM_ENTITLEMENT) == TEAM_ID,
            "The provisioning profile Team ID does not match the signing team.")
    require(entitlements.get("aps-environment") == "production", "The App Store profile lacks the production APNs entitlement.")
    app_id = entitlements.get(APP_ENTITLEMENT)
    prefixes = profile.get("ApplicationIdentifierPrefix")
    require(isinstance(prefixes, list) and app_id in [f"{prefix}.{BUNDLE_ID}" for prefix in prefixes],
            "The provisioning profile does not authorize the explicit signing Bundle ID.")

    now = datetime.now(timezone.utc)
    creation = profile.get("CreationDate")
    expiration = profile.get("ExpirationDate")
    require(isinstance(creation, datetime) and isinstance(expiration, datetime)
            and creation.replace(tzinfo=timezone.utc) <= now < expiration.replace(tzinfo=timezone.utc),
            "The provisioning profile is outside its validity period.")
    platforms = profile.get("Platform")
    require(isinstance(platforms, list) and "iOS" in platforms and "ProvisionedDevices" not in profile
            and not profile.get("ProvisionsAllDevices") and entitlements.get("get-task-allow") is False,
            "The provisioning profile must be an iOS App Store distribution profile.")
    certificates = profile.get("DeveloperCertificates")
    require(isinstance(certificates, list) and certificate in certificates,
            "The provisioning profile does not contain the imported Apple Distribution certificate.")
    uuid = profile.get("UUID", "")
    require(isinstance(uuid, str) and re.fullmatch(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", uuid),
            "The provisioning profile UUID is missing or invalid.")
    return uuid, app_id


def archive_and_export(temp, profile_uuid, identity_sha1, build_number):
    archive = temp / "PenguinRemote.xcarchive"
    export_dir = temp / "export"
    export_plist = temp / "ExportOptions.plist"
    options = {
        "method": "app-store-connect",
        "destination": "export",
        "signingStyle": "manual",
        "signingCertificate": identity_sha1,
        "teamID": TEAM_ID,
        "provisioningProfiles": {BUNDLE_ID: profile_uuid},
        "manageAppVersionAndBuildNumber": False,
    }
    help_text = run_tool("Read xcodebuild export options", "xcodebuild", "-help",
                         capture=True, include_stderr=True).decode()
    fields = re.split(r"(?m)^[ \t]+(\w+)[ \t]*:[ \t]+[^\r\n]+", help_text)
    documented = dict(zip(fields[1::2], fields[2::2]))
    for key in options:
        require(key in documented, f"Runner xcodebuild -help does not list export option {key}.")
    require(re.search(r"\bapp-store-connect\b", documented["method"]),
            "Runner xcodebuild -help does not list the app-store-connect export method.")
    require(re.search(r"\bexport\b", documented["destination"]),
            "Runner xcodebuild -help does not list the local export destination.")
    export_plist.write_bytes(plistlib.dumps(options))
    print("Xcode export options checked (app-store-connect, local export, manual signing).", flush=True)

    build_settings = [f"CURRENT_PROJECT_VERSION={build_number}"] if build_number else []
    run_tool("Archive PenguinRemote for iOS devices", "xcodebuild", "-project", "PenguinRemote.xcodeproj",
             "-scheme", "PenguinRemote", "-configuration", "Release", "-sdk", "iphoneos",
             "-destination", "generic/platform=iOS",
             "-derivedDataPath", temp / "DerivedData", "-archivePath", archive,
             "CODE_SIGN_STYLE=Manual", f"CODE_SIGN_IDENTITY={identity_sha1}", f"DEVELOPMENT_TEAM={TEAM_ID}",
             f"PRODUCT_BUNDLE_IDENTIFIER={BUNDLE_ID}", f"PROVISIONING_PROFILE_SPECIFIER={profile_uuid}",
             *build_settings, "archive",
             diagnostics=XCODE_DIAGNOSTICS)
    print("Signed device archive created.", flush=True)
    run_tool("Export the App Store Connect IPA", "xcodebuild", "-exportArchive", "-archivePath", archive,
             "-exportOptionsPlist", export_plist, "-exportPath", export_dir, diagnostics=XCODE_DIAGNOSTICS)
    ipas = list(export_dir.glob("*.ipa"))
    require(len(ipas) == 1 and ipas[0].is_file(), "The export must produce exactly one IPA.")
    return ipas[0]


def verify_executable(executable):
    architectures = run_tool("Read the exported Mach-O architectures", "xcrun", "lipo",
                             "-archs", executable, capture=True).decode().split()
    require(architectures, "The exported executable does not contain any Mach-O slices.")
    for architecture in architectures:
        builds = run_tool("Read the exported Mach-O platform and SDK", "xcrun", "vtool",
                          "-arch", architecture, "-show-build", executable, capture=True)
        commands = re.findall(rb"(?m)^[ \t]*cmd[ \t]+(\S+)[ \t]*$", builds)
        require(commands == [b"LC_BUILD_VERSION"], "Each exported Mach-O slice must have one LC_BUILD_VERSION.")
        platforms = re.findall(rb"(?m)^[ \t]*platform[ \t]+(\S+)[ \t]*$", builds)
        require(platforms == [b"IOS"], "The exported executable must contain only iOS device platform slices.")
        sdk_versions = re.findall(rb"(?m)^[ \t]*sdk[ \t]+([0-9]+)(?:\.[0-9]+)*[ \t]*$", builds)
        require(len(sdk_versions) == 1 and int(sdk_versions[0]) >= MIN_DISTRIBUTION_MAJOR,
                f"Each exported Mach-O slice must use iOS SDK {MIN_DISTRIBUTION_MAJOR} or later.")


def verify_connection_illustrations(app):
    # Decode the packaged PNGs to uncompressed pixels outside the signed bundle.
    with tempfile.TemporaryDirectory() as temp:
        for page in ("options", "failure"):
            for theme in ("light", "dark"):
                path = app / f"connection-{page}-{theme}.png"
                require(path.is_file() and path.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"),
                        f"Missing or invalid connection illustration: {path.name}")
                bitmap = Path(temp) / f"{path.stem}.bmp"
                run_tool(f"Decode {path.name}", "/usr/bin/sips", "-s", "format", "bmp", path, "--out", bitmap)
                require(bitmap.is_file() and bitmap.stat().st_size > 0,
                        f"No decoded bitmap for {path.name}")
    print("Decoded light and dark illustrations for connection options and failure in the app bundle.", flush=True)


def verify_app_icon(app, info):
    icons = info.get("CFBundleIcons", {})
    primary = icons.get("CFBundlePrimaryIcon", {}) if isinstance(icons, dict) else {}
    require(isinstance(primary, dict) and primary.get("CFBundleIconName") == "AppIcon",
            "The exported IPA does not declare AppIcon as its primary icon.")
    catalog = app / "Assets.car"
    require(catalog.is_file() and catalog.stat().st_size > 0,
            "The exported IPA is missing the compiled asset catalog.")
    icon_names = primary.get("CFBundleIconFiles")
    require(isinstance(icon_names, list) and icon_names and all(
        isinstance(name, str) and re.fullmatch(r"AppIcon[A-Za-z0-9_-]*(?:\.png)?", name)
        for name in icon_names
    ), "The exported IPA does not list any compiled AppIcon files.")
    for name in icon_names:
        stem = Path(name).stem
        candidates = [app / f"{stem}{scale}.png" for scale in ("", "@2x", "@3x")]
        require(any(path.is_file() and path.stat().st_size > 0 for path in candidates),
                f"The exported IPA is missing its declared icon file {stem}.")
    print("Verified AppIcon in the exported IPA: primary icon metadata, compiled catalog, and bundled PNG files.",
          flush=True)


def verify_ipa(ipa, temp, profile_data, app_id, certificate, build_number):
    unpacked = temp / "unpacked"
    run_tool("Validate IPA ZIP integrity", "unzip", "-tq", ipa)
    run_tool("Extract the IPA", "ditto", "-x", "-k", ipa, unpacked)
    apps = list((unpacked / "Payload").glob("*.app"))
    require(len(apps) == 1 and apps[0].is_dir(), "The IPA must contain exactly one top-level app in Payload.")
    app = apps[0]
    verify_privacy_manifest(app, artifact="signed IPA app bundle")
    verify_connection_illustrations(app)
    run_tool("Strictly verify the exported code signature", "codesign", "--verify", "--deep", "--strict", app)

    info = read_plist((app / "Info.plist").read_bytes(), "Exported Info.plist")
    require(info.get("CFBundleIdentifier") == BUNDLE_ID, "The exported Info.plist Bundle ID does not match.")
    require(info.get("ITSAppUsesNonExemptEncryption") is False,
            "The exported Info.plist must set ITSAppUsesNonExemptEncryption to Boolean false.")
    print("Verified ITSAppUsesNonExemptEncryption: Boolean false in the exported IPA.", flush=True)
    verify_app_icon(app, info)
    require(info.get("CFBundleSupportedPlatforms") == ["iPhoneOS"] and info.get("DTPlatformName") == "iphoneos",
            "The exported Info.plist must identify the iPhoneOS device platform.")
    sdk_name = re.fullmatch(r"iphoneos([0-9]+)(?:\.[0-9]+)*", str(info.get("DTSDKName", "")))
    require(sdk_name and int(sdk_name[1]) >= MIN_DISTRIBUTION_MAJOR,
            f"The exported app must use iOS SDK {MIN_DISTRIBUTION_MAJOR} or later.")
    families = info.get("UIDeviceFamily")
    require(isinstance(families, list) and 1 in families, "The exported app must support the iPhone device family.")
    executable = info.get("CFBundleExecutable")
    require(isinstance(executable, str) and re.fullmatch(r"[^/\\]+", executable)
            and (app / executable).is_file(), "The exported app executable is missing or invalid.")
    verify_executable(app / executable)

    signature = run_tool("Read the exported signature", "codesign", "--display", "--verbose=4", app,
                         capture=True, include_stderr=True).decode()
    require(re.findall(r"(?m)^TeamIdentifier=(.*)$", signature) == [TEAM_ID],
            "The exported signature Team ID does not match.")
    run_tool("Extract the exported signature's certificate chain",
             "codesign", "--display", "--extract-certificates", app, cwd=temp)
    require((temp / "codesign0").is_file(), "The exported signature did not provide a leaf certificate.")
    leaf = (temp / "codesign0").read_bytes()
    require(hashlib.sha256(leaf).digest() == hashlib.sha256(certificate).digest(),
            "The exported signature leaf certificate SHA-256 does not match the imported identity.")

    signed_entitlements = read_plist(run_tool(
        "Read the exported entitlements", "codesign", "--display", "--entitlements", "-", "--xml", app, capture=True,
    ), "Exported entitlements")
    require(signed_entitlements.get(APP_ENTITLEMENT) == app_id,
            "The exported application-identifier entitlement does not match the profile.")
    require(signed_entitlements.get(TEAM_ENTITLEMENT) == TEAM_ID,
            "The exported team-identifier entitlement does not match the signing team.")
    require(signed_entitlements.get("aps-environment") == "production", "The exported app lacks the production APNs entitlement.")
    require(not signed_entitlements.get("get-task-allow"), "The exported signature allows debugging.")
    embedded = app / "embedded.mobileprovision"
    require(embedded.is_file(), "The exported IPA is missing its embedded provisioning profile.")
    require(embedded.read_bytes() == profile_data,
            "The embedded profile differs from the validated App Store provisioning profile.")
    version = info.get("CFBundleShortVersionString")
    build = info.get("CFBundleVersion")
    require(isinstance(version, str) and version and isinstance(build, str) and build,
            "The exported app is missing its version or build number.")
    if build_number:
        require(build == build_number, f"The exported IPA build number does not match build_number ({build_number}).")
    return version, build


def main():
    os.umask(0o077)
    build_number = read_build_number()
    # Drop all secrets from the environment before invoking any external tool.
    p12_secret = take_secret("IOS_DISTRIBUTION_P12_BASE64")
    password = take_secret("IOS_DISTRIBUTION_P12_PASSWORD")
    profile_secret = take_secret("IOS_PROVISIONING_PROFILE_BASE64")
    validate_toolchain()
    runner_temp = Path(os.environ["RUNNER_TEMP"])
    with tempfile.TemporaryDirectory(prefix="penguin-ios-signing-", dir=runner_temp) as directory:
        temp = Path(directory)
        p12 = temp / "distribution.p12"
        p12.write_bytes(decode_secret("IOS_DISTRIBUTION_P12_BASE64", p12_secret))
        profile_data = decode_secret("IOS_PROVISIONING_PROFILE_BASE64", profile_secret)
        del p12_secret, profile_secret
        with ExitStack() as cleanup:
            identity_sha1, certificate = import_identity(temp, p12, password, cleanup)
            del password
            print("Usable Apple Distribution identity confirmed.", flush=True)
            profile_file = temp / "distribution.mobileprovision"
            profile_file.write_bytes(profile_data)
            profile_plist = run_tool("Decode the provisioning profile", "security", "cms", "-D",
                                     "-i", profile_file, capture=True)
            profile_uuid, app_id = validate_profile(read_plist(profile_plist, "Provisioning profile"), certificate)
            profile_dir = Path.home() / "Library/Developer/Xcode/UserData/Provisioning Profiles"
            profile_dir.mkdir(parents=True, exist_ok=True)
            installed_profile = profile_dir / f"{profile_uuid}.mobileprovision"
            with installed_profile.open("xb") as file:
                cleanup.callback(installed_profile.unlink, missing_ok=True)
                file.write(profile_data)
            print("App Store provisioning profile checked and installed.", flush=True)

            ipa = archive_and_export(temp, profile_uuid, identity_sha1, build_number)
            version, build = verify_ipa(ipa, temp, profile_data, app_id, certificate, build_number)

        output_dir = Path(tempfile.mkdtemp(prefix="penguin-ios-ipa-", dir=runner_temp))
        final_ipa = ipa.rename(output_dir / ipa.name)

    digest = hashlib.sha256()
    with final_ipa.open("rb") as file:
        for chunk in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(chunk)
    print(f"IPA: {final_ipa.name} ({final_ipa.stat().st_size} bytes)")
    print(f"SHA-256: {digest.hexdigest()}")
    print(f"Version {version} (build {build})")
    print(f"Verification passed: ZIP, iOS device platform and SDK, {BUNDLE_ID}, team {TEAM_ID}, "
          "AppIcon, strict code signature, leaf certificate SHA-256, entitlements, and embedded profile.")
    print(f"Runner-local IPA: {final_ipa}")

    github_output = os.environ.get("GITHUB_OUTPUT")
    if github_output:
        outputs = {"ipa_path": str(final_ipa), "version": version, "build_number": build}
        require(all("\r" not in value and "\n" not in value for value in outputs.values()),
                "Verified IPA outputs must be single-line values.")
        with open(github_output, "a", encoding="utf-8") as file:
            for name, value in outputs.items():
                file.write(f"{name}={value}\n")


def handle_termination(_signal, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, handle_termination)
    try:
        main()
    except BuildError as error:
        sys.exit(f"iOS signing failed: {error}")
    except OSError as error:
        sys.exit(f"iOS signing failed during runner file I/O ({error.strerror}).")
    except KeyboardInterrupt:
        sys.exit("iOS signing interrupted.")
