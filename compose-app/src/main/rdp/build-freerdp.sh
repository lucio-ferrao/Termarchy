#!/usr/bin/env bash
# Compila a libtermarchy-rdp.so do separador "Ecrã do PC": o núcleo do FreeRDP 3 (winpr, libfreerdp e a parte comum
# do cliente, só com os canais que o separador usa) e o OpenSSL, ambos estáticos, ligados com termarchy_rdp.c numa só
# biblioteca que só exporta as suas funções JNI. O código que nada chama sai na ligação (--gc-sections), para que o
# APK leve só o que o separador usa. O H.264 é descodificado pelo telemóvel (MediaCodec): nenhuma biblioteca de
# codecs a mais.
#
#   build-freerdp.sh <ABI> <pasta das bibliotecas> <pasta dos avisos de licença>
#
# As fontes (a etiqueta do FreeRDP, a versão do OpenSSL, verificada pelo hash) e as compilações intermédias ficam em
# FREERDP_WORK_DIR (por omissão build/freerdp-android na raiz do repositório), para que um clean do Gradle não as
# recomece. Cada configuração deste script tem a sua pasta: mudá-lo recompila tudo. Precisa do NDK
# (ANDROID_NDK_HOME ou ANDROID_NDK_ROOT), cmake, ninja, perl, make e, na primeira vez, da rede.
set -euo pipefail

ABI="${1:?ABI, por exemplo arm64-v8a}"
OUT_DIR="${2:?pasta das bibliotecas}"
NOTICES_DIR="${3:?pasta dos avisos de licença}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../../.." && pwd)"
WORK="${FREERDP_WORK_DIR:-$ROOT/build/freerdp-android}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API=24

FREERDP_VERSION=3.35.0
OPENSSL_VERSION=openssl-4.0.1
OPENSSL_SHA256=2db3f3a0d6ea4b59e1f094ace2c8cd536dffb87cdc39084c5afa1e6f7f37dd09

if [ -z "$NDK" ] || [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
    echo "build-freerdp.sh: ANDROID_NDK_HOME tem de apontar para o NDK" >&2
    exit 1
fi
case "$ABI" in
    arm64-v8a) OPENSSL_TARGET=android-arm64 ;;
    armeabi-v7a) OPENSSL_TARGET=android-arm ;;
    x86_64) OPENSSL_TARGET=android-x86_64 ;;
    *) echo "build-freerdp.sh: ABI não suportada: $ABI" >&2; exit 1 ;;
esac

TOOLCHAIN="$NDK/build/cmake/android.toolchain.cmake"
NDK_BIN="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
JOBS="$(nproc 2>/dev/null || echo 4)"
# código pequeno, cada função e cada objeto na sua secção, para que a ligação final deite fora o que nada chama; sem
# tabelas de desenrolamento (a pilha de um crash segue-se pelos frame pointers, que o FreeRDP mantém)
SECTIONS="-Os -ffunction-sections -fdata-sections -fno-unwind-tables -fno-asynchronous-unwind-tables"

FREERDP_SRC="$WORK/FreeRDP-$FREERDP_VERSION"
OPENSSL_SRC="$WORK/$OPENSSL_VERSION"
# as compilações desta configuração (versões, opções, NDK)
CONFIG_ID="$( { cat "${BASH_SOURCE[0]}"; echo "$NDK"; } | sha256sum | cut -c1-12)"
BUILD="$WORK/$ABI-$CONFIG_ID"
PREFIX="$BUILD/prefix"
mkdir -p "$BUILD"

if [ ! -f "$FREERDP_SRC/CMakeLists.txt" ]; then
    git clone --quiet --depth 1 --branch "$FREERDP_VERSION" https://github.com/FreeRDP/FreeRDP.git "$FREERDP_SRC"
fi

if [ ! -f "$PREFIX/lib/libcrypto.a" ]; then
    if [ ! -f "$OPENSSL_SRC/Configure" ]; then
        tarball="$WORK/$OPENSSL_VERSION.tar.gz"
        curl -fsSL -o "$tarball" \
            "https://github.com/openssl/openssl/releases/download/$OPENSSL_VERSION/$OPENSSL_VERSION.tar.gz"
        echo "$OPENSSL_SHA256  $tarball" | sha256sum -c --quiet
        tar -xzf "$tarball" -C "$WORK"
        rm -f "$tarball"
    fi
    mkdir -p "$BUILD/openssl"
    (
        cd "$BUILD/openssl"
        export PATH="$NDK_BIN:$PATH" ANDROID_NDK_ROOT="$NDK"
        # TLS 1.2 e 1.3 com os algoritmos habituais, para a ligação RDP, e nada mais: o RC4, o MD4 e o MD5 do NTLM
        # são os do próprio FreeRDP
        perl "$OPENSSL_SRC/Configure" "$OPENSSL_TARGET" -U__ANDROID_API__ -D__ANDROID_API__=$API $SECTIONS \
            no-shared no-module no-tests no-apps no-docs no-engine no-comp no-dtls no-ssl3 no-tls1 no-tls1_1 \
            no-srp no-legacy no-quic no-ui-console no-async no-ct no-sm2 no-sm3 no-sm4 no-camellia no-aria \
            no-seed no-idea no-bf no-cast no-rc2 no-rc4 no-rc5 no-md4 no-mdc2 no-whirlpool no-rmd160 no-siphash \
            no-ocb no-gost no-ec2m no-ml-dsa no-ml-kem no-slh-dsa no-lms no-sm2-precomp \
            --prefix="$PREFIX" --libdir=lib >/dev/null
        make -j"$JOBS" build_libs >/dev/null
        make install_dev >/dev/null
    )
fi

if [ ! -f "$PREFIX/lib/libfreerdp3.a" ]; then
    # canais: o dos canais dinâmicos, o do pipeline gráfico, o do controlo do ecrã, o rdpdr (sem dispositivos: o
    # FreeRDP 3 exige-o com a deteção automática da rede, que o KRdp usa) e o rdpsnd, que o FreeRDP junta sempre ao
    # rdpdr (só com o som "fake", sem sistemas de som); todos os outros desligados
    channels_off=()
    for options in "$FREERDP_SRC"/channels/*/ChannelOptions.cmake; do
        name="$(basename "$(dirname "$options")")"
        case "$name" in
            drdynvc | rdpgfx | disp | rdpdr | rdpsnd) ;;
            *) channels_off+=("-DCHANNEL_${name^^}:BOOL=OFF") ;;
        esac
    done
    cmake -S "$FREERDP_SRC" -B "$BUILD/freerdp" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$API \
        -DCMAKE_BUILD_TYPE=MinSizeRel -DCMAKE_C_FLAGS="$SECTIONS" \
        -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib -DCMAKE_PREFIX_PATH="$PREFIX" \
        -DCMAKE_FIND_ROOT_PATH="$PREFIX" -DOPENSSL_ROOT_DIR="$PREFIX" -DOPENSSL_USE_STATIC_LIBS=ON \
        -DBUILD_SHARED_LIBS=OFF -DWITH_OPENSSL=ON -DWITH_MEDIACODEC=ON \
        -DWITH_INTERNAL_RC4=ON -DWITH_INTERNAL_MD4=ON -DWITH_INTERNAL_MD5=ON \
        -DWITH_CLIENT_COMMON=ON -DWITH_CLIENT=OFF -DWITH_CLIENT_SDL=OFF -DWITH_CHANNELS=ON \
        -DWITH_SERVER=OFF -DWITH_SAMPLE=OFF -DWITH_PROXY=OFF -DWITH_SHADOW=OFF -DWITH_PLATFORM_SERVER=OFF \
        -DWITH_MANPAGES=OFF -DWITH_WINPR_TOOLS=OFF -DWITH_FFMPEG=OFF -DWITH_SWSCALE=OFF -DWITH_OPENH264=OFF \
        -DWITH_OPUS=OFF -DWITH_OPENSLES=OFF -DWITH_AAUDIO=OFF -DWITH_CJSON_REQUIRED=OFF -DWITH_JSONC_REQUIRED=OFF \
        -DWITH_JSON_DISABLED=ON -DWITH_URIPARSER=OFF -DWITH_KRB5=OFF -DWITH_PCSC=OFF -DWITH_SMARTCARD_EMULATE=OFF \
        -DWITH_JPEG=OFF -DWINPR_UTILS_IMAGE_PNG=OFF -DWINPR_UTILS_IMAGE_WEBP=OFF -DWINPR_UTILS_IMAGE_JPEG=OFF \
        -DWITH_CAIRO=OFF -DWITH_FUSE=OFF -DWITH_SYSTEMD=OFF -DWITH_CCACHE=OFF -DWITH_CLANG_FORMAT=OFF \
        -DWITH_VERBOSE_WINPR_ASSERT=OFF -DWITH_DEBUG_ALL=OFF -DBUILD_TESTING=OFF \
        -DWITHOUT_FREERDP_3x_DEPRECATED=ON -DWITHOUT_WINPR_3x_DEPRECATED=ON \
        "${channels_off[@]}" >/dev/null
    cmake --build "$BUILD/freerdp" -j"$JOBS" -- --quiet
    cmake --install "$BUILD/freerdp" >/dev/null
fi

cmake -S "$HERE" -B "$BUILD/bridge" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$API \
    -DCMAKE_BUILD_TYPE=MinSizeRel -DCMAKE_PREFIX_PATH="$PREFIX" -DCMAKE_FIND_ROOT_PATH="$PREFIX" \
    -DOPENSSL_ROOT_DIR="$PREFIX" -DOPENSSL_USE_STATIC_LIBS=ON >/dev/null
cmake --build "$BUILD/bridge" -- --quiet
mkdir -p "$OUT_DIR" "$NOTICES_DIR"
"$NDK_BIN/llvm-strip" --strip-unneeded -o "$OUT_DIR/libtermarchy-rdp.so" "$BUILD/bridge/libtermarchy-rdp.so"

# os avisos das licenças (Apache 2.0) do que vai dentro da biblioteca, no APK
cp "$FREERDP_SRC/LICENSE" "$NOTICES_DIR/FreeRDP-LICENSE.txt"
cp "$OPENSSL_SRC/LICENSE.txt" "$NOTICES_DIR/OpenSSL-LICENSE.txt"
cat > "$NOTICES_DIR/README.txt" <<EOF
libtermarchy-rdp.so contains FreeRDP $FREERDP_VERSION (https://www.freerdp.com) and OpenSSL ${OPENSSL_VERSION#openssl-}
(https://www.openssl.org), both under the Apache License 2.0, built from unmodified sources.
EOF
