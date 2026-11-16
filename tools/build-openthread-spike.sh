#!/bin/bash
# Machbarkeitstest: OpenThread (POSIX, ot-cli) für das Panel bauen und einen Netzwerk-Funkstick (z. B. SLZB-06
# mit Thread-RCP-Firmware, Port 6638) vom Tablet aus ansprechen. Kein Teil der App – nur zum Ausprobieren per adb.
#
#   tools/build-openthread-spike.sh <arbeitsverzeichnis>
#   adb push <arbeitsverzeichnis>/build-android/src/posix/ot-cli /data/local/tmp/ot/ot-cli
#   adb shell 'cd /data/local/tmp/ot && ./ot-cli "spinel+hdlc+forkpty:///system/bin/nc?forkpty-arg=<IP>&forkpty-arg=6638"'
#   dann z. B.: scan | dataset init new | dataset commit active | ifconfig up | thread start | state
#
# Braucht cmake und ninja im PATH (z. B. python3 -m venv venv && venv/bin/pip install cmake ninja).
set -euo pipefail
WORK="${1:?Arbeitsverzeichnis angeben}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Library/Android/sdk/ndk/* | tail -1)}"
mkdir -p "$WORK" && cd "$WORK"
[ -d openthread ] || git clone --depth 1 https://github.com/openthread/openthread.git
(cd openthread && git submodule update --init --depth 1 --recursive)
# OT_ANDROID_NDK: ohne AOSP-Bibliotheken (cutils) bauen. NETIF/UDP aus: nur Funk und Thread-Stack, kein tun-Gerät.
cmake -GNinja -S openthread -B build-android \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-34 \
  -DCMAKE_BUILD_TYPE=Release -DOT_PLATFORM=posix -DOT_POSIX_RCP_HDLC_BUS=ON -DOT_ANDROID_NDK=ON \
  -DCMAKE_C_FLAGS=-DOPENTHREAD_CONFIG_ANDROID_NDK_ENABLE=1 -DCMAKE_CXX_FLAGS=-DOPENTHREAD_CONFIG_ANDROID_NDK_ENABLE=1 \
  -DOT_READLINE=OFF -DOT_FTD=ON -DOT_MTD=OFF -DOT_RCP=OFF -DOT_BORDER_ROUTER=ON \
  -DOT_PLATFORM_NETIF=OFF -DOT_PLATFORM_UDP=OFF -DBUILD_TESTING=OFF -DOT_COMPILE_WARNING_AS_ERROR=OFF
ninja -C build-android ot-cli
