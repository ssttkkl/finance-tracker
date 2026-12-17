#!/bin/sh
# 从固定的发行包安装动态库与许可文件，校验通过前不解包。
set -eu
dest=${1:?请指定 ft-server 所在目录}
case "$(uname -s)-$(uname -m)" in
 Darwin-arm64) target=mac-arm64; digest=ff8b91a67548f723170700a4b6ca68d4facf40c12996b503f33b7a8b440fbc45 ;;
 Darwin-x86_64) target=mac-x64; digest=db2e919b147fb3135ee7a8c4ee6266facf0639c29c15f4b057b13d57a0101122 ;;
 Linux-aarch64) target=linux-arm64; digest=f45c3e58b3d1a478533ac19fd8a508e19c6bb847a98de6b320c0e51b14628971 ;;
 Linux-x86_64) target=linux-x64; digest=d9a0530e58ba813240eb699ad47c1c699e4dd6f967941b4a76ca1e9e61f38d89 ;;
 *) echo "没有适用于此平台的 PDFium 安装包" >&2; exit 1 ;;
esac
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -fsSL --proto '=https' --retry 3 --max-time 180 \
  "https://github.com/bblanchon/pdfium-binaries/releases/download/chromium/8206/pdfium-$target.tgz" -o "$tmp/pdfium.tgz"
(
 cd "$tmp"
 if command -v sha256sum >/dev/null; then
   echo "$digest  pdfium.tgz" | sha256sum -c -
 else
   echo "$digest  pdfium.tgz" | shasum -a 256 -c -
 fi
 tar xzf pdfium.tgz lib LICENSE licenses VERSION
)
mkdir -p "$dest/pdfium-notices"
cp -R "$tmp/LICENSE" "$tmp/licenses" "$tmp/VERSION" "$dest/pdfium-notices/"
install -m 755 "$tmp"/lib/libpdfium.* "$dest/"
