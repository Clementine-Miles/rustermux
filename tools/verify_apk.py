#!/usr/bin/env python3
"""Check the native libraries and embedded bootstrap in a rustermux APK."""

import argparse
from hashlib import sha256
import os
from pathlib import Path, PurePosixPath
import re
import struct
import subprocess
from zipfile import BadZipFile, ZipFile


ROOT = Path(__file__).resolve().parents[1]
BUILD_PROPERTIES = dict(line.split("=", 1) for line in (ROOT / "gradle.properties").read_text().splitlines()
                        if line and not line.startswith("#"))
ABI = "arm64-v8a"
PACKAGE = "com.termux"
MIN_SDK = 34
TARGET_SDK = 28
NATIVE_API = 34
PUBLIC_TEST_CERTIFICATE = "b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1"
APK_SIGNING_MAGIC = b"APK Sig Block 42"
BOOTSTRAP_PIN = ROOT / "app/bootstrap.sha256"
EM_AARCH64 = 183
ET_DYN = 3
PT_LOAD = 1
PT_INTERP = 3
PT_NOTE = 4
PT_GNU_STACK = 0x6474E551
PT_GNU_RELRO = 0x6474E552
PF_X = 1
MIN_LOAD_ALIGNMENT = 16384
API_EXECUTABLE = "libtermux-api-client.so"
EXPECTED_LIBRARIES = {
    "liblocal-socket.so",
    "librustermux.so",
    "libtermux.so",
    API_EXECUTABLE,
    "libtermux-bootstrap.so",
}
JNI_EXPORTS = {
    "librustermux.so": {"Java_com_termux_shared_termux_settings_config_NativeConfig_invoke"},
    "libtermux.so": {
        "Java_com_termux_process_JNI_" + name for name in (
            "spawn", "spawnWithoutTerminal", "closeMaster", "setPtyWindowSize", "observeExit", "reap", "signal",
        )
    },
    "liblocal-socket.so": {
        "Java_com_termux_shared_net_socket_local_LocalSocketManager_" + name for name in (
            "createServerSocket", "isStaleFilesystemSocket", "accept", "read", "send", "setTimeouts",
            "readPeerCredentials", "shutdownSocket", "closeSocket",
        )
    },
    "libtermux-bootstrap.so": {"Java_com_termux_app_TermuxInstaller_getZip"},
}
API_WRAPPERS = {
    f"termux-{command}" for command in (
        "battery-status", "clipboard-get", "clipboard-set", "notification",
        "notification-channel", "notification-remove", "share", "storage-get",
        "toast", "vibrate", "volume", "saf-create", "saf-dirs", "saf-ls",
        "saf-managedir", "saf-mkdir", "saf-read", "saf-rm", "saf-stat", "saf-write",
    )
}
PRIVATE_API_COMPONENTS = {
    "com.termux.api.TermuxApiReceiver",
    "com.termux.api.apis.ShareAPI$ContentProvider",
    "com.termux.api.apis.SAFAPI$SAFActivity",
    "com.termux.api.apis.StorageGetAPI$StorageActivity",
}
EXPORTED_COMPONENTS = {
    "com.termux.app.TermuxActivity",
    "com.termux.app.api.file.FileShareReceiverActivity",
    "com.termux.app.api.file.FileViewReceiverActivity",
    "com.termux.filepicker.TermuxDocumentsProvider",
}
EXPECTED_PERMISSIONS = {
    "android.permission." + permission for permission in (
        "INTERNET", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE",
        "WAKE_LOCK", "FOREGROUND_SERVICE", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "POST_NOTIFICATIONS", "VIBRATE",
    )
}
RETIRED_DRAWABLES = {
    "current_session", "current_session_black", "session_background_selected",
    "session_background_black_selected", "session_ripple", "session_ripple_black",
}


def verify_aarch64(name, binary):
    if binary[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"{name} is not a 64-bit little-endian ELF")
    if struct.unpack_from("<H", binary, 18)[0] != EM_AARCH64:
        raise ValueError(f"{name} does not target AArch64")



def android_sdk_notes(notes):
    offset = 0
    while offset < len(notes):
        namesz, descsz, kind = struct.unpack_from("<III", notes, offset)
        name_offset = offset + 12
        desc_offset = name_offset + ((namesz + 3) & ~3)
        offset = desc_offset + ((descsz + 3) & ~3)
        if offset > len(notes):
            raise ValueError("Invalid ELF note bounds")
        if kind == 1 and notes[name_offset:name_offset + namesz] == b"Android\0" and descsz >= 4:
            yield struct.unpack_from("<I", notes, desc_offset)[0]


def verify_elf(name, binary, *, native_api=None, executable=False):
    verify_aarch64(name, binary)
    table_offset = struct.unpack_from("<Q", binary, 32)[0]
    entry_size, entry_count = struct.unpack_from("<HH", binary, 54)
    if entry_size != 56 or table_offset + entry_size * entry_count > len(binary):
        raise ValueError(f"{name} has an invalid ELF program header table")

    load_count = 0
    interpreters = []
    sdk_notes = []
    stack_flags = []
    relro = False
    for offset in range(table_offset, table_offset + entry_size * entry_count, entry_size):
        segment_type, flags, file_offset, virtual_address, _, file_size, _, alignment = (
            struct.unpack_from("<II6Q", binary, offset)
        )
        if segment_type == PT_LOAD:
            load_count += 1
            if alignment < MIN_LOAD_ALIGNMENT or (
                virtual_address - file_offset
            ) % MIN_LOAD_ALIGNMENT:
                raise ValueError(f"{name} has a load segment incompatible with 16 KiB pages")
        elif native_api is not None:
            if segment_type in (PT_INTERP, PT_NOTE) and file_offset + file_size > len(binary):
                raise ValueError(f"{name} has an ELF segment outside the file")
            if segment_type == PT_INTERP:
                interpreters.append(binary[file_offset:file_offset + file_size])
            elif segment_type == PT_NOTE:
                sdk_notes.extend(android_sdk_notes(binary[file_offset:file_offset + file_size]))
            elif segment_type == PT_GNU_STACK:
                stack_flags.append(flags)
            elif segment_type == PT_GNU_RELRO:
                relro = True
    if load_count == 0:
        raise ValueError(f"{name} has no ELF load segments")
    if native_api is not None:
        if sdk_notes != [native_api]:
            raise ValueError(f"{name} must declare Android native API {native_api}, found {sdk_notes}")
        if struct.unpack_from("<H", binary, 16)[0] != ET_DYN:
            raise ValueError(f"{name} must be a shared object or a PIE executable")
        if not stack_flags or any(flags & PF_X for flags in stack_flags) or not relro:
            raise ValueError(f"{name} requires a non-executable stack and RELRO")
        expected_interpreters = [b"/system/bin/linker64\0"] if executable else []
        if interpreters != expected_interpreters:
            raise ValueError(f"{name} has an unexpected Android ELF interpreter")
        if executable and not struct.unpack_from("<Q", binary, 24)[0]:
            raise ValueError(f"{name} has no executable entry point")


def verify_jni_exports(name, binary, expected):
    section_offset = struct.unpack_from("<Q", binary, 40)[0]
    entry_size, entry_count = struct.unpack_from("<HH", binary, 58)
    if entry_size != 64 or section_offset + entry_size * entry_count > len(binary):
        raise ValueError(f"{name} has an invalid ELF section header table")

    def read_section(index):
        return struct.unpack_from("<IIQQQQIIQQ", binary, section_offset + entry_size * index)

    exports = set()
    for index in range(entry_count):
        _, kind, _, _, offset, size, link, _, _, symbol_size = read_section(index)
        if kind != 11:  # SHT_DYNSYM
            continue
        if symbol_size != 24 or size % symbol_size or link >= entry_count or offset + size > len(binary):
            raise ValueError(f"{name} has an invalid dynamic symbol table")
        _, string_kind, _, _, string_offset, string_size, *_ = read_section(link)
        if string_kind != 3 or string_offset + string_size > len(binary):
            raise ValueError(f"{name} has an invalid dynamic symbol string table")
        strings = binary[string_offset:string_offset + string_size]
        for cursor in range(offset, offset + size, symbol_size):
            start, info, visibility, section, _, _ = struct.unpack_from("<IBBHQQ", binary, cursor)
            if section == 0 or (info >> 4) not in (1, 2) or (visibility & 3) not in (0, 3):
                continue
            end = strings.find(b"\0", start)
            if end == -1:
                raise ValueError(f"{name} has an invalid dynamic symbol name")
            symbol = strings[start:end]
            if symbol.startswith((b"Java_", b"JNI_")):
                exports.add(symbol.decode("ascii"))

    if exports != expected:
        raise ValueError(f"{name} JNI exports changed: {', '.join(sorted(exports ^ expected))}")


def verify_manifest(apk_path, build_tools):
    badging = subprocess.check_output(
        [build_tools / "aapt2", "dump", "badging", apk_path], text=True
    ).splitlines()
    package = re.fullmatch(r"package: name='([^']+)'.*", badging[0]) if badging else None
    if package is None or package.group(1) != PACKAGE:
        raise ValueError(f"APK package must be {PACKAGE}")
    if f"minSdkVersion:'{MIN_SDK}'" not in badging or f"targetSdkVersion:'{TARGET_SDK}'" not in badging:
        raise ValueError(f"APK must declare minimum SDK {MIN_SDK} and target SDK {TARGET_SDK}")
    if [line.strip() for line in badging if line.startswith("native-code:")] != [
        f"native-code: '{ABI}'"
    ]:
        raise ValueError(f"APK must declare only the {ABI} ABI")
    if "application-debuggable" in badging:
        raise ValueError("APK is debuggable")
    permissions = {
        match.group(1) for line in badging
        if (match := re.match(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'", line))
    }
    unexpected = sorted(permissions - EXPECTED_PERMISSIONS)
    missing = sorted(EXPECTED_PERMISSIONS - permissions)
    if unexpected or missing:
        raise ValueError(f"APK permissions changed (unexpected: {unexpected}, missing: {missing})")
    print(f"Verified {PACKAGE}, minimum SDK {MIN_SDK}, target SDK {TARGET_SDK}, and a non-debuggable manifest")


def verify_surface(apk, apk_path, build_tools):
    wrapper_dir = "assets/termux-api/bin/"
    wrappers = {entry[len(wrapper_dir):] for entry in apk.namelist() if entry.startswith(wrapper_dir) and not entry.endswith("/")}
    if wrappers != API_WRAPPERS:
        raise ValueError(f"Unexpected bundled API wrapper changes: {', '.join(sorted(wrappers ^ API_WRAPPERS))}")

    manifest = subprocess.check_output(
        [build_tools / "aapt2", "dump", "xmltree", apk_path, "--file", "AndroidManifest.xml"], text=True
    ).splitlines()
    components = {}
    for index, line in enumerate(manifest):
        component = re.match(r"^( +)E: (?:activity|activity-alias|receiver|service|provider) ", line)
        if component is None:
            continue
        prefix = " " * (len(component.group(1)) + 2)
        attrs = {}
        for attribute in manifest[index + 1:]:
            if not attribute.startswith(prefix + "A: "):
                break
            match = re.match(r"\s+A: http://schemas.android.com/apk/res/android:(\w+)\([^)]*\)=(\S+)", attribute)
            if match:
                attrs[match.group(1)] = match.group(2).strip('"')
        if "name" in attrs:
            components[attrs["name"]] = attrs
    public = {name for name, attrs in components.items() if attrs.get("exported") == "true"}
    if public != EXPORTED_COMPONENTS:
        raise ValueError(f"Unexpected exported component changes: {', '.join(sorted(public ^ EXPORTED_COMPONENTS))}")
    api_components = {name for name in components if name.startswith("com.termux.api.")}
    if api_components != PRIVATE_API_COMPONENTS or any(components[name].get("exported") != "false" for name in api_components):
        raise ValueError("Unexpected or exported Android API component")
    if components.get("com.termux.app.TermuxService", {}).get("exported") != "false":
        raise ValueError("The terminal service must be present and explicitly private")
    sharing = components["com.termux.api.apis.ShareAPI$ContentProvider"]
    if sharing.get("authorities") != "com.termux.api.sharedfiles" or sharing.get("grantUriPermissions") != "true":
        raise ValueError("Android API sharing must use per-URI grants")
    if components["com.termux.filepicker.TermuxDocumentsProvider"].get("permission") != "android.permission.MANAGE_DOCUMENTS":
        raise ValueError("The exported documents provider must require MANAGE_DOCUMENTS")

    resources = subprocess.check_output([build_tools / "aapt2", "dump", "resources", apk_path], text=True)
    drawables = set(re.findall(r"^\s+resource\s+0x[\da-f]+ drawable/(\w+)", resources, re.M))
    if drawables & RETIRED_DRAWABLES:
        raise ValueError(f"APK retains sidebar drawables: {', '.join(sorted(drawables & RETIRED_DRAWABLES))}")
    print(f"Verified {len(wrappers)} bundled API commands, private IPC, and retired API and sidebar exclusions")


def verify_signature(apk, apk_path, build_tools):
    has_jar_signature = any(
        entry.startswith("META-INF/") and entry.upper().endswith((".RSA", ".DSA", ".EC", ".SF"))
        for entry in apk.namelist()
    )
    apk.fp.seek(apk.start_dir - len(APK_SIGNING_MAGIC))
    has_apk_signature = apk.fp.read(len(APK_SIGNING_MAGIC)) == APK_SIGNING_MAGIC
    if not (has_jar_signature or has_apk_signature):
        print("Unsigned Release APK")
        return
    signers = subprocess.check_output(
        [build_tools / "apksigner", "verify", "--print-certs", apk_path], text=True
    )
    if "CN=Android Debug" in signers or PUBLIC_TEST_CERTIFICATE in signers.lower():
        raise ValueError("APK is signed with an unsupported debug or public test certificate")
    print("Verified Release APK signature")


def verify_apk(apk_path, bootstrap_path, build_tools):
    subprocess.run([build_tools / "zipalign", "-c", "-P", "16", "4", apk_path], check=True)
    verify_manifest(apk_path, build_tools)
    bootstrap = bootstrap_path.read_bytes()
    if sha256(bootstrap).hexdigest() != BOOTSTRAP_PIN.read_text().strip():
        raise ValueError("The bootstrap archive does not match the pinned SHA-256")
    bootstrap_elfs = 0
    with ZipFile(bootstrap_path) as archive:
        archive.getinfo("bin/bash")
        for entry in archive.infolist():
            with archive.open(entry) as file:
                header = file.read(4)
                if header == b"\x7fELF" or entry.filename == "bin/bash":
                    verify_elf(f"bootstrap {entry.filename}", header + file.read())
                    bootstrap_elfs += 1

    with ZipFile(apk_path) as apk:
        verify_surface(apk, apk_path, build_tools)
        libraries = set()
        for entry in apk.infolist():
            parts = PurePosixPath(entry.filename).parts
            if entry.is_dir() or not parts:
                continue
            if parts[0] != "lib":
                with apk.open(entry) as file:
                    if file.read(4) == b"\x7fELF":
                        raise ValueError(f"Unexpected ELF file outside lib/: {entry.filename}")
                continue
            if len(parts) != 3 or parts[1] != ABI or parts[2] in libraries:
                raise ValueError(f"Unexpected APK native entry {entry.filename}")
            library = parts[2]
            libraries.add(library)
            binary = apk.read(entry)
            verify_elf(entry.filename, binary, native_api=NATIVE_API, executable=library == API_EXECUTABLE)
            if library in JNI_EXPORTS:
                verify_jni_exports(entry.filename, binary, JNI_EXPORTS[library])
            if library == "libtermux-bootstrap.so" and binary.count(bootstrap) != 1:
                raise ValueError("The bootstrap library must contain one copy of the AArch64 archive")

        if libraries != EXPECTED_LIBRARIES:
            raise ValueError(f"APK native libraries changed: {', '.join(sorted(libraries ^ EXPECTED_LIBRARIES))}")
        verify_signature(apk, apk_path, build_tools)
    print(
        f"Verified {len(libraries)} AArch64 APK libraries and "
        f"{bootstrap_elfs} AArch64 ELF files in its embedded bootstrap"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument(
        "--bootstrap", type=Path, default=Path("app/build/generated/bootstrap/bootstrap-aarch64.zip")
    )
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    parser.add_argument(
        "--build-tools", type=Path,
        default=Path(sdk) / "build-tools" / BUILD_PROPERTIES["buildToolsVersion"] if sdk else None,
    )
    args = parser.parse_args()
    if args.build_tools is None:
        parser.error("set ANDROID_HOME or pass --build-tools")
    try:
        verify_apk(args.apk, args.bootstrap, args.build_tools)
    except (BadZipFile, OSError, ValueError, KeyError, struct.error, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
