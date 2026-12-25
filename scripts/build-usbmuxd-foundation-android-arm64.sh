#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NATIVE="$ROOT/DroidTools/native"
SRC="$NATIVE/upstream-src"
PREFIX="$NATIVE/upstream-install"
OUT="$ROOT/DroidTools/native/upstream-artifacts/arm64-v8a"
NDK_VERSION="27.2.12479018"
NDK="$ANDROID_HOME/ndk/$NDK_VERSION"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
HOST="aarch64-linux-android"
API="26"
JOBS="$(nproc)"

: "${ANDROID_HOME:?ANDROID_HOME is required}"
: "${NDK:?Android NDK $NDK_VERSION is required}"

rm -rf "$SRC" "$PREFIX" "$OUT"
mkdir -p "$SRC" "$PREFIX" "$OUT" "$PREFIX/lib/pkgconfig" "$OUT/lib" "$OUT/bin" "$OUT/include" "$OUT/licenses"

export PATH="$TOOLCHAIN:$PATH"
export CC="$TOOLCHAIN/aarch64-linux-android${API}-clang"
export CXX="$TOOLCHAIN/aarch64-linux-android${API}-clang++"
export AR="$TOOLCHAIN/llvm-ar"
export RANLIB="$TOOLCHAIN/llvm-ranlib"
export STRIP="$TOOLCHAIN/llvm-strip"
export CFLAGS="-O2 -fPIC"
export CXXFLAGS="-O2 -fPIC"
export LDFLAGS="-L$PREFIX/lib"
export PKG_CONFIG="$RUNNER_TEMP/pkg-config"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
ln -sf "$(command -v pkg-config)" "$PKG_CONFIG"

clone_tag() {
  local repo="$1" tag="$2" dir="$3"
  git clone --quiet --depth 1 --branch "$tag" "https://github.com/libimobiledevice/$repo.git" "$dir"
  printf '%s %s\n' "$repo" "$tag" | tee -a "$OUT/SOURCE_VERSIONS.txt"
}

build_autotools() {
  local dir="$1"; shift
  (
    cd "$dir"
    ./autogen.sh --host="$HOST" --prefix="$PREFIX" --disable-static --enable-shared "$@"
    make -j"$JOBS"
    make install
  )
}

# libusb is built with its supported Android NDK makefiles. usbmuxd uses this
# library to access the iPhone's usbmux interface; it does not use Android USB
# APIs directly.
git clone --quiet --depth 1 --branch v1.0.30 https://github.com/libusb/libusb.git "$SRC/libusb"
printf 'libusb v1.0.30\n' | tee -a "$OUT/SOURCE_VERSIONS.txt"
(
  cd "$SRC/libusb/android/jni"
  "$NDK/ndk-build" APP_ABI=arm64-v8a APP_PLATFORM=android-26
)
LIBUSB_SO="$SRC/libusb/android/libs/arm64-v8a/libusb1.0.so"
test -s "$LIBUSB_SO"
install -m 755 "$LIBUSB_SO" "$PREFIX/lib/libusb1.0.so"
cat > "$PREFIX/lib/pkgconfig/libusb-1.0.pc" <<EOF
prefix=$PREFIX
exec_prefix=\${prefix}
libdir=\${prefix}/lib
includedir=$SRC/libusb/libusb
Name: libusb-1.0
Description: USB access library (Android ARM64 NDK build)
Version: 1.0.30
Libs: -L\${libdir} -lusb1.0
Cflags: -I\${includedir}
EOF

clone_tag libplist 2.8.1 "$SRC/libplist"
build_autotools "$SRC/libplist" --without-cython --without-tools --without-tests

clone_tag libimobiledevice-glue 1.3.3 "$SRC/libimobiledevice-glue"
build_autotools "$SRC/libimobiledevice-glue"

clone_tag libusbmuxd 2.1.1 "$SRC/libusbmuxd"
build_autotools "$SRC/libusbmuxd" --without-inotify

# Preflight is disabled because it is an optional Linux helper that depends on
# libimobiledevice. Android bionic provides pthread APIs through libc rather than
# a separate -lpthread library, so adapt the upstream configure check accordingly.
# Also make the Unix socket/PID-file paths configurable for Android app-private storage.
git clone --quiet --depth 1 --branch 1.1.1 https://github.com/libimobiledevice/usbmuxd.git "$SRC/usbmuxd"
printf 'usbmuxd 1.1.1\n' | tee -a "$OUT/SOURCE_VERSIONS.txt"

# AC_FUNC_MALLOC/REALLOC apply GNU libc-specific zero-size allocation probes.
# On Android these probes can incorrectly request gnulib rpl_malloc/rpl_realloc,
# which usbmuxd does not bundle. Bionic supplies the native functions, so omit
# those replacement probes before regenerating configure.
python3 - "$SRC/usbmuxd/configure.ac" <<'PY'
from pathlib import Path
import re, sys
p = Path(sys.argv[1])
s = p.read_text()
s, malloc_count = re.subn(r'^\\s*AC_FUNC_MALLOC\\s* "$SRC/usbmuxd/src/main.c" "$SRC/usbmuxd/src/utils.h" <<'PY'
from pathlib import Path
import sys

configure_path = Path(sys.argv[1])
configure = configure_path.read_text()
old = "AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])"
new = """case ${host_os} in
  *android*)
    AC_CHECK_FUNC([pthread_create], [], [AC_MSG_ERROR([pthread_create is required on Android])])
    AC_CHECK_FUNC([pthread_mutex_lock], [], [AC_MSG_ERROR([pthread_mutex_lock is required on Android])])
    libpthread_LIBS=""
    AC_SUBST([libpthread_LIBS])
    ;;
  *)
    AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])
    ;;
esac"""
if configure.count(old) != 1:
    raise SystemExit("Could not locate upstream pthread configure check")
configure_path.write_text(configure.replace(old, new))

main_path = Path(sys.argv[2])
main = main_path.read_text()
needle = "\tparse_opts(argc, argv);"
replacement = """\tconst char *socket_override = getenv("USBMUXD_SOCKET_PATH");
\tconst char *lockfile_override = getenv("USBMUXD_LOCKFILE");
\tif (socket_override && *socket_override) {
\t\tsocket_path = socket_override;
\t}
\tif (lockfile_override && *lockfile_override) {
\t\tlockfile = lockfile_override;
\t}

\tparse_opts(argc, argv);"""
if main.count(needle) != 1:
    raise SystemExit("Could not locate usbmuxd main() option initialization")
main_path.write_text(main.replace(needle, replacement))

# usbmuxd 1.1.1 declares PLIST_FORMAT_XML/BINARY in its private enum, while
# libplist >= 2.3 exports the same enumerator names. Rename only usbmuxd's
# private enum constants (the existing call sites continue to use libplist's
# numerically identical public values), matching the established MacPorts fix.
utils_path = Path(sys.argv[3])
utils = utils_path.read_text()
utils = utils.replace("PLIST_FORMAT_XML", "USBD_PLIST_FORMAT_XML")
utils = utils.replace("PLIST_FORMAT_BINARY", "USBD_PLIST_FORMAT_BINARY")
if "USBD_PLIST_FORMAT_XML" not in utils or "USBD_PLIST_FORMAT_BINARY" not in utils:
    raise SystemExit("Failed to apply usbmuxd/libplist enumerator compatibility patch")
utils_path.write_text(utils)
PY

(
  cd "$SRC/usbmuxd"
  # Autoconf's AC_FUNC_MALLOC/REALLOC assumes GNU libc's malloc(0) behavior.
  # Android Bionic does not satisfy that GNU-specific probe, but it provides
  # conforming malloc/realloc itself; avoid generating unavailable rpl_* shims.
  if [[ "$HOST" == *android* ]]; then
    export ac_cv_func_malloc_0_nonnull=yes
    export ac_cv_func_realloc_0_nonnull=yes
  fi
  ./autogen.sh --host="$HOST" --prefix="$PREFIX" --without-preflight --without-systemd
  make -j"$JOBS"
  make install
)

# Collect runtime files and public headers without integrating them into the
# APK yet. The next phase must validate daemon startup and USB device discovery
# on the rooted Android phone before the existing transport can be replaced.
cp -a "$PREFIX/lib/"*.so* "$OUT/lib/"
cp -a "$PREFIX/include/." "$OUT/include/"
install -m 755 "$PREFIX/sbin/usbmuxd" "$OUT/bin/usbmuxd"
if [[ -x "$PREFIX/bin/iproxy" ]]; then
  install -m 755 "$PREFIX/bin/iproxy" "$OUT/bin/iproxy"
fi

for item in "libplist:$SRC/libplist" "libimobiledevice-glue:$SRC/libimobiledevice-glue" "libusbmuxd:$SRC/libusbmuxd" "usbmuxd:$SRC/usbmuxd" "libusb:$SRC/libusb"; do
  name="${item%%:*}"
  path="${item#*:}"
  find "$path" -maxdepth 2 -type f \( -name 'COPYING*' -o -name 'LICENSE*' \) -print -quit | while read -r license; do
    cp "$license" "$OUT/licenses/$name-$(basename "$license")"
  done
done

READELF="$TOOLCHAIN/llvm-readelf"
for f in "$OUT/bin/usbmuxd" "$OUT/lib/"*.so*; do
  [[ -f "$f" ]] || continue
  "$READELF" -h "$f" | grep -q 'AArch64' || {
    echo "Not an AArch64 binary: $f" >&2
    exit 1
  }
done

export LD_LIBRARY_PATH="$PREFIX/lib"
"$OUT/bin/usbmuxd" --help >/dev/null 2>&1 || {
  echo "usbmuxd help smoke test failed" >&2
  exit 1
}
if [[ -x "$OUT/bin/iproxy" ]]; then
  "$OUT/bin/iproxy" --help >/dev/null 2>&1 || true
fi

cat > "$OUT/BUILD-REPORT.txt" <<EOF
DroidTools upstream USBMux foundation
Target: arm64-v8a
Android API: $API
NDK: $NDK_VERSION
Compiler: $CC
TLS: unchanged; this phase does not replace the current mbedTLS Lockdown path.
Runtime integration: NOT ENABLED. This artifact is a build-only validation bundle.
Built components: libusb, libplist, libimobiledevice-glue, libusbmuxd, usbmuxd.
Daemon preflight/systemd integration: disabled; Android launches usbmuxd manually.
EOF

tar -czf "$ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz" -C "$OUT" .
echo "Built ARM64 foundation: $ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz"
, '', s, flags=re.M)
s, realloc_count = re.subn(r'^\\s*AC_FUNC_REALLOC\\s* "$SRC/usbmuxd/src/main.c" "$SRC/usbmuxd/src/utils.h" <<'PY'
from pathlib import Path
import sys

configure_path = Path(sys.argv[1])
configure = configure_path.read_text()
old = "AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])"
new = """case ${host_os} in
  *android*)
    AC_CHECK_FUNC([pthread_create], [], [AC_MSG_ERROR([pthread_create is required on Android])])
    AC_CHECK_FUNC([pthread_mutex_lock], [], [AC_MSG_ERROR([pthread_mutex_lock is required on Android])])
    libpthread_LIBS=""
    AC_SUBST([libpthread_LIBS])
    ;;
  *)
    AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])
    ;;
esac"""
if configure.count(old) != 1:
    raise SystemExit("Could not locate upstream pthread configure check")
configure_path.write_text(configure.replace(old, new))

main_path = Path(sys.argv[2])
main = main_path.read_text()
needle = "\tparse_opts(argc, argv);"
replacement = """\tconst char *socket_override = getenv("USBMUXD_SOCKET_PATH");
\tconst char *lockfile_override = getenv("USBMUXD_LOCKFILE");
\tif (socket_override && *socket_override) {
\t\tsocket_path = socket_override;
\t}
\tif (lockfile_override && *lockfile_override) {
\t\tlockfile = lockfile_override;
\t}

\tparse_opts(argc, argv);"""
if main.count(needle) != 1:
    raise SystemExit("Could not locate usbmuxd main() option initialization")
main_path.write_text(main.replace(needle, replacement))

# usbmuxd 1.1.1 declares PLIST_FORMAT_XML/BINARY in its private enum, while
# libplist >= 2.3 exports the same enumerator names. Rename only usbmuxd's
# private enum constants (the existing call sites continue to use libplist's
# numerically identical public values), matching the established MacPorts fix.
utils_path = Path(sys.argv[3])
utils = utils_path.read_text()
utils = utils.replace("PLIST_FORMAT_XML", "USBD_PLIST_FORMAT_XML")
utils = utils.replace("PLIST_FORMAT_BINARY", "USBD_PLIST_FORMAT_BINARY")
if "USBD_PLIST_FORMAT_XML" not in utils or "USBD_PLIST_FORMAT_BINARY" not in utils:
    raise SystemExit("Failed to apply usbmuxd/libplist enumerator compatibility patch")
utils_path.write_text(utils)
PY

(
  cd "$SRC/usbmuxd"
  # Autoconf's AC_FUNC_MALLOC/REALLOC assumes GNU libc's malloc(0) behavior.
  # Android Bionic does not satisfy that GNU-specific probe, but it provides
  # conforming malloc/realloc itself; avoid generating unavailable rpl_* shims.
  if [[ "$HOST" == *android* ]]; then
    export ac_cv_func_malloc_0_nonnull=yes
    export ac_cv_func_realloc_0_nonnull=yes
  fi
  ./autogen.sh --host="$HOST" --prefix="$PREFIX" --without-preflight --without-systemd
  make -j"$JOBS"
  make install
)

# Collect runtime files and public headers without integrating them into the
# APK yet. The next phase must validate daemon startup and USB device discovery
# on the rooted Android phone before the existing transport can be replaced.
cp -a "$PREFIX/lib/"*.so* "$OUT/lib/"
cp -a "$PREFIX/include/." "$OUT/include/"
install -m 755 "$PREFIX/sbin/usbmuxd" "$OUT/bin/usbmuxd"
if [[ -x "$PREFIX/bin/iproxy" ]]; then
  install -m 755 "$PREFIX/bin/iproxy" "$OUT/bin/iproxy"
fi

for item in "libplist:$SRC/libplist" "libimobiledevice-glue:$SRC/libimobiledevice-glue" "libusbmuxd:$SRC/libusbmuxd" "usbmuxd:$SRC/usbmuxd" "libusb:$SRC/libusb"; do
  name="${item%%:*}"
  path="${item#*:}"
  find "$path" -maxdepth 2 -type f \( -name 'COPYING*' -o -name 'LICENSE*' \) -print -quit | while read -r license; do
    cp "$license" "$OUT/licenses/$name-$(basename "$license")"
  done
done

READELF="$TOOLCHAIN/llvm-readelf"
for f in "$OUT/bin/usbmuxd" "$OUT/lib/"*.so*; do
  [[ -f "$f" ]] || continue
  "$READELF" -h "$f" | grep -q 'AArch64' || {
    echo "Not an AArch64 binary: $f" >&2
    exit 1
  }
done

export LD_LIBRARY_PATH="$PREFIX/lib"
"$OUT/bin/usbmuxd" --help >/dev/null 2>&1 || {
  echo "usbmuxd help smoke test failed" >&2
  exit 1
}
if [[ -x "$OUT/bin/iproxy" ]]; then
  "$OUT/bin/iproxy" --help >/dev/null 2>&1 || true
fi

cat > "$OUT/BUILD-REPORT.txt" <<EOF
DroidTools upstream USBMux foundation
Target: arm64-v8a
Android API: $API
NDK: $NDK_VERSION
Compiler: $CC
TLS: unchanged; this phase does not replace the current mbedTLS Lockdown path.
Runtime integration: NOT ENABLED. This artifact is a build-only validation bundle.
Built components: libusb, libplist, libimobiledevice-glue, libusbmuxd, usbmuxd.
Daemon preflight/systemd integration: disabled; Android launches usbmuxd manually.
EOF

tar -czf "$ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz" -C "$OUT" .
echo "Built ARM64 foundation: $ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz"
, '', s, flags=re.M)
if malloc_count != 1 or realloc_count != 1:
    raise SystemExit(f"Expected one AC_FUNC_MALLOC and AC_FUNC_REALLOC; got {malloc_count} and {realloc_count}")
p.write_text(s)
PY

python3 - "$SRC/usbmuxd/configure.ac" "$SRC/usbmuxd/src/main.c" "$SRC/usbmuxd/src/utils.h" <<'PY'
from pathlib import Path
import sys

configure_path = Path(sys.argv[1])
configure = configure_path.read_text()
old = "AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])"
new = """case ${host_os} in
  *android*)
    AC_CHECK_FUNC([pthread_create], [], [AC_MSG_ERROR([pthread_create is required on Android])])
    AC_CHECK_FUNC([pthread_mutex_lock], [], [AC_MSG_ERROR([pthread_mutex_lock is required on Android])])
    libpthread_LIBS=""
    AC_SUBST([libpthread_LIBS])
    ;;
  *)
    AC_CHECK_LIB(pthread, [pthread_create, pthread_mutex_lock], [AC_SUBST(libpthread_LIBS,[-lpthread])], [AC_MSG_ERROR([libpthread is required to build usbmuxd])])
    ;;
esac"""
if configure.count(old) != 1:
    raise SystemExit("Could not locate upstream pthread configure check")
configure_path.write_text(configure.replace(old, new))

main_path = Path(sys.argv[2])
main = main_path.read_text()
needle = "\tparse_opts(argc, argv);"
replacement = """\tconst char *socket_override = getenv("USBMUXD_SOCKET_PATH");
\tconst char *lockfile_override = getenv("USBMUXD_LOCKFILE");
\tif (socket_override && *socket_override) {
\t\tsocket_path = socket_override;
\t}
\tif (lockfile_override && *lockfile_override) {
\t\tlockfile = lockfile_override;
\t}

\tparse_opts(argc, argv);"""
if main.count(needle) != 1:
    raise SystemExit("Could not locate usbmuxd main() option initialization")
main_path.write_text(main.replace(needle, replacement))

# usbmuxd 1.1.1 declares PLIST_FORMAT_XML/BINARY in its private enum, while
# libplist >= 2.3 exports the same enumerator names. Rename only usbmuxd's
# private enum constants (the existing call sites continue to use libplist's
# numerically identical public values), matching the established MacPorts fix.
utils_path = Path(sys.argv[3])
utils = utils_path.read_text()
utils = utils.replace("PLIST_FORMAT_XML", "USBD_PLIST_FORMAT_XML")
utils = utils.replace("PLIST_FORMAT_BINARY", "USBD_PLIST_FORMAT_BINARY")
if "USBD_PLIST_FORMAT_XML" not in utils or "USBD_PLIST_FORMAT_BINARY" not in utils:
    raise SystemExit("Failed to apply usbmuxd/libplist enumerator compatibility patch")
utils_path.write_text(utils)
PY

(
  cd "$SRC/usbmuxd"
  # Autoconf's AC_FUNC_MALLOC/REALLOC assumes GNU libc's malloc(0) behavior.
  # Android Bionic does not satisfy that GNU-specific probe, but it provides
  # conforming malloc/realloc itself; avoid generating unavailable rpl_* shims.
  if [[ "$HOST" == *android* ]]; then
    export ac_cv_func_malloc_0_nonnull=yes
    export ac_cv_func_realloc_0_nonnull=yes
  fi
  ./autogen.sh --host="$HOST" --prefix="$PREFIX" --without-preflight --without-systemd
  make -j"$JOBS"
  make install
)

# Collect runtime files and public headers without integrating them into the
# APK yet. The next phase must validate daemon startup and USB device discovery
# on the rooted Android phone before the existing transport can be replaced.
cp -a "$PREFIX/lib/"*.so* "$OUT/lib/"
cp -a "$PREFIX/include/." "$OUT/include/"
install -m 755 "$PREFIX/sbin/usbmuxd" "$OUT/bin/usbmuxd"
if [[ -x "$PREFIX/bin/iproxy" ]]; then
  install -m 755 "$PREFIX/bin/iproxy" "$OUT/bin/iproxy"
fi

for item in "libplist:$SRC/libplist" "libimobiledevice-glue:$SRC/libimobiledevice-glue" "libusbmuxd:$SRC/libusbmuxd" "usbmuxd:$SRC/usbmuxd" "libusb:$SRC/libusb"; do
  name="${item%%:*}"
  path="${item#*:}"
  find "$path" -maxdepth 2 -type f \( -name 'COPYING*' -o -name 'LICENSE*' \) -print -quit | while read -r license; do
    cp "$license" "$OUT/licenses/$name-$(basename "$license")"
  done
done

READELF="$TOOLCHAIN/llvm-readelf"
for f in "$OUT/bin/usbmuxd" "$OUT/lib/"*.so*; do
  [[ -f "$f" ]] || continue
  "$READELF" -h "$f" | grep -q 'AArch64' || {
    echo "Not an AArch64 binary: $f" >&2
    exit 1
  }
done

export LD_LIBRARY_PATH="$PREFIX/lib"
"$OUT/bin/usbmuxd" --help >/dev/null 2>&1 || {
  echo "usbmuxd help smoke test failed" >&2
  exit 1
}
if [[ -x "$OUT/bin/iproxy" ]]; then
  "$OUT/bin/iproxy" --help >/dev/null 2>&1 || true
fi

cat > "$OUT/BUILD-REPORT.txt" <<EOF
DroidTools upstream USBMux foundation
Target: arm64-v8a
Android API: $API
NDK: $NDK_VERSION
Compiler: $CC
TLS: unchanged; this phase does not replace the current mbedTLS Lockdown path.
Runtime integration: NOT ENABLED. This artifact is a build-only validation bundle.
Built components: libusb, libplist, libimobiledevice-glue, libusbmuxd, usbmuxd.
Daemon preflight/systemd integration: disabled; Android launches usbmuxd manually.
EOF

tar -czf "$ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz" -C "$OUT" .
echo "Built ARM64 foundation: $ROOT/droidtools-usbmuxd-foundation-arm64.tar.gz"
