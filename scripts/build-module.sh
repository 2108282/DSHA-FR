#!/usr/bin/env bash
# ============================================================
# 本地一键打包 Magisk / KernelSU 刷机包
# 用法:
#   ./scripts/build-module.sh          # 默认打包全内置完整版
#   ./scripts/build-module.sh --lite   # 打包 Lite（保留基础 scripts，热更新仅取 lite-update/ 显式载荷）
# ============================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODULE_DIR="$ROOT_DIR/magisk-module"
OUTPUT_DIR="$ROOT_DIR/dist"
mkdir -p "$OUTPUT_DIR"

MODE="${1:-full}"

if [ "$MODE" = "--lite" ] || [ "$MODE" = "lite" ]; then
    echo "==> 正在准备打包【DSHA 极速热更新包】(Lite, 基础脚本与选定的容器更新)..."
    STAGE_LITE="/tmp/dsha_build_lite_$$"
    mkdir -p "$STAGE_LITE"
    cleanup_lite() {
        rm -rf --one-file-system "$STAGE_LITE" 2>/dev/null || python3 -c "import shutil; shutil.rmtree('$STAGE_LITE', ignore_errors=True)" 2>/dev/null || true
    }
    trap cleanup_lite EXIT INT TERM

    cp -rf "$MODULE_DIR/META-INF" "$STAGE_LITE/"
    if [ -f "$ROOT_DIR/lite-update/module.prop" ]; then
        cp -f "$ROOT_DIR/lite-update/module.prop" "$STAGE_LITE/module.prop"
    else
        cp -f "$MODULE_DIR/module.prop" "$STAGE_LITE/module.prop"
    fi
    cp -f "$MODULE_DIR/service.sh" "$STAGE_LITE/"
    cp -f "$MODULE_DIR/action.sh" "$STAGE_LITE/"
    cp -f "$MODULE_DIR/uninstall.sh" "$STAGE_LITE/"
    cp -f "$MODULE_DIR/customize.lite.sh" "$STAGE_LITE/customize.sh"
    cp -a "$MODULE_DIR/scripts" "$STAGE_LITE/"

    # 保留全部基础控制脚本；共享 overlay 和历史 patches 不进入 Lite。
    # 未来容器热更新只取显式载荷，占位文件不进入安装包。
    for payload in rootfs-overlay; do
        source_dir="$ROOT_DIR/lite-update/$payload"
        if [ -d "$source_dir" ] && [ -n "$(find "$source_dir" -mindepth 1 ! -type d ! -name '.gitkeep' -print -quit)" ]; then
            mkdir -p "$STAGE_LITE/$payload"
            tar --exclude='.gitkeep' -cf - -C "$source_dir" . | tar -xf - -C "$STAGE_LITE/$payload"
        fi
    done

    # 跨容器/宿主的协同文件由声明式清单选择，不在安装器硬编码业务文件名。
    coordinated="$ROOT_DIR/lite-update/coordinated-update.list"
    if [ -f "$coordinated" ]; then
        while IFS= read -r entry || [ -n "$entry" ]; do
            case "$entry" in ''|\#*) continue ;; esac
            case "$entry" in scripts/*|rootfs-overlay/*) ;; *) echo "无效协同更新路径: $entry" >&2; exit 1 ;; esac
            case "/$entry/" in */../*|*/./*|*//*) echo "不安全协同更新路径: $entry" >&2; exit 1 ;; esac
            [ -f "$STAGE_LITE/$entry" ] || [ -L "$STAGE_LITE/$entry" ] || { echo "缺少协同更新载荷: $entry" >&2; exit 1; }
        done < "$coordinated"
        cp -f "$coordinated" "$STAGE_LITE/coordinated-update.list"
    fi

    cd "$STAGE_LITE"
    chmod +x customize.sh service.sh action.sh uninstall.sh
    if [ -d scripts ]; then
        find scripts -type f -name '*.sh' -exec chmod +x {} +
    fi
    python3 -c "import os; p='$OUTPUT_DIR/dsha_ksu_native_lite.zip'; os.path.exists(p) and os.remove(p)" 2>/dev/null || true
    zip -r -9 "$OUTPUT_DIR/dsha_ksu_native_lite.zip" . >/dev/null
    cd "$ROOT_DIR"
    echo "✓ 极速热更新包已生成: $OUTPUT_DIR/dsha_ksu_native_lite.zip"
    ls -lh "$OUTPUT_DIR/dsha_ksu_native_lite.zip"
    exit 0
fi

# 完整包编译流程（步骤完全保持不变）
echo "==> 正在准备打包【DSHA 全内置完整刷机包】(含纯净 rootfs.tar.gz)..."
ROOTFS_TAG="${ROOTFS_TAG:-0.3.0-alpha.1-rootfs}"
ROOTFS_EXPECTED_SHA256="${ROOTFS_SHA256:-}"
if [ -z "$ROOTFS_EXPECTED_SHA256" ]; then
    if [ "$ROOTFS_TAG" = "0.3.0-alpha.1-rootfs" ]; then
        ROOTFS_EXPECTED_SHA256="cda89e46ecb71212d74d25e595ca1015aaf97b0ddeee66e9685c0e95192a70c4"
    else
        echo "错误: 自定义 ROOTFS_TAG=$ROOTFS_TAG 时必须显式设置 ROOTFS_SHA256" >&2
        exit 1
    fi
fi
if [[ ! "$ROOTFS_EXPECTED_SHA256" =~ ^[a-fA-F0-9]{64}$ ]]; then
    echo "错误: ROOTFS_SHA256 必须是 64 位十六进制 SHA-256" >&2
    exit 1
fi
TAR_SRC=""
for p in "$ROOT_DIR/magisk-module/rootfs.tar.gz" \
         "$ROOT_DIR/rootfs.tar.gz" \
         "/sdcard/Download/DSHA/rootfs.tar.gz" \
         "/data/media/0/Download/DSHA/rootfs.tar.gz"; do
    if [ -f "$p" ]; then TAR_SRC="$p"; break; fi
done

# 若本地未找到底包，自动从官方 Release 下载已验证的精简底包
if [ -z "$TAR_SRC" ]; then
    echo "--> 未检测到本地底包，正在自动从官方 Release (${ROOTFS_TAG}) 下载纯净底包..."
    DOWN_URL="${ROOTFS_URL:-https://github.com/${GITHUB_REPOSITORY:-2108282/DSHA-FR}/releases/download/${ROOTFS_TAG}/rootfs.tar.gz}"
    mkdir -p /tmp/dsha_download
    DL_FILE="/tmp/dsha_download/rootfs.tar.gz"
    DL_OK=0

    # 1. 优先尝试 GitHub 官方 CLI 工具 (在 Actions 环境下具备原生认证与高抗抖动性)
    if command -v gh >/dev/null 2>&1; then
        echo "  [下载通道 1] 使用 gh CLI 下载..."
        if gh release download "$ROOTFS_TAG" --repo "${GITHUB_REPOSITORY:-2108282/DSHA-FR}" --pattern "rootfs.tar.gz" --dir /tmp/dsha_download 2>/dev/null && [ -s "$DL_FILE" ]; then
            DL_OK=1
        fi
    fi

    # 2. 备选高可靠 Python 流式下载器 (显式指定 User-Agent，自动跟随 CDN 重定向，规避 curl 404)
    if [ "$DL_OK" = "0" ] && command -v python3 >/dev/null 2>&1; then
        echo "  [下载通道 2] 使用 Python 原生流式下载器..."
        if python3 -c '
import urllib.request, sys, time
url = sys.argv[1]
dst = sys.argv[2]
req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36"})
for attempt in range(1, 4):
    try:
        print(f"    第 {attempt} 次连接尝试...")
        with urllib.request.urlopen(req, timeout=60) as resp:
            total = int(resp.headers.get("Content-Length", 0))
            downloaded = 0
            with open(dst, "wb") as f:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk: break
                    f.write(chunk)
                    downloaded += len(chunk)
            print(f"    ✓ 下载完成: {downloaded} 字节")
            sys.exit(0)
    except Exception as e:
        print(f"    ⚠️ 异常: {e}")
        time.sleep(2)
sys.exit(1)
' "$DOWN_URL" "$DL_FILE" && [ -s "$DL_FILE" ]; then
            DL_OK=1
        fi
    fi

    # 3. 备选带 Header 的 curl
    if [ "$DL_OK" = "0" ] && command -v curl >/dev/null 2>&1; then
        echo "  [下载通道 3] 使用 curl 下载..."
        if curl -L -A "Mozilla/5.0 (X11; Linux x86_64)" --retry 3 -f -o "$DL_FILE" "$DOWN_URL" 2>/dev/null && [ -s "$DL_FILE" ]; then
            DL_OK=1
        fi
    fi

    # 4. 备选 wget
    if [ "$DL_OK" = "0" ] && command -v wget >/dev/null 2>&1; then
        echo "  [下载通道 4] 使用 wget 下载..."
        if wget -U "Mozilla/5.0 (X11; Linux x86_64)" -t 3 -O "$DL_FILE" "$DOWN_URL" 2>/dev/null && [ -s "$DL_FILE" ]; then
            DL_OK=1
        fi
    fi

    if [ "$DL_OK" = "0" ]; then
        echo "错误: 纯净底包下载失败，请手动将 rootfs.tar.gz 放入 /sdcard/Download/DSHA/ 目录" >&2
        exit 1
    fi
    TAR_SRC="$DL_FILE"
fi

echo "  使用底包原料: $TAR_SRC"
ACTUAL_ROOTFS_SHA256=$(sha256sum "$TAR_SRC" | awk '{print $1}')
if [ "$ACTUAL_ROOTFS_SHA256" != "${ROOTFS_EXPECTED_SHA256,,}" ]; then
    echo "错误: rootfs SHA-256 不匹配，拒绝继续合成" >&2
    echo "  期望: ${ROOTFS_EXPECTED_SHA256,,}" >&2
    echo "  实际: $ACTUAL_ROOTFS_SHA256" >&2
    exit 1
fi
echo "  ✓ rootfs SHA-256 验证通过: $ACTUAL_ROOTFS_SHA256"

# 总装将输入下载到合成输出的同一路径；保留原始输入供权限对齐和成品验收。
if [ "$(realpath "$TAR_SRC")" = "$(realpath -m "$MODULE_DIR/rootfs.tar.gz")" ]; then
    BASE_COPY_DIR=$(mktemp -d /tmp/dsha_full_base.XXXXXXXX)
    cleanup_base_copy() {
        python3 - "$BASE_COPY_DIR" <<'PY'
import pathlib, shutil, sys
path = pathlib.Path(sys.argv[1]).resolve()
assert path.parent == pathlib.Path('/tmp') and path.name.startswith('dsha_full_base.')
shutil.rmtree(path)
PY
    }
    trap cleanup_base_copy EXIT
    cp --reflink=auto "$TAR_SRC" "$BASE_COPY_DIR/rootfs.tar.gz"
    TAR_SRC="$BASE_COPY_DIR/rootfs.tar.gz"
fi

# 若存在 rootfs-overlay，则调用动态层叠引擎合成，确保包含最新插件
if [ -d "$ROOT_DIR/rootfs-overlay" ] && [ -f "$ROOT_DIR/tools/dynamic-rootfs-merge.sh" ]; then
    echo "  检测到 rootfs-overlay，执行动态反射合成..."
    bash "$ROOT_DIR/tools/dynamic-rootfs-merge.sh" "$TAR_SRC" "$ROOT_DIR/rootfs-overlay" "$MODULE_DIR/rootfs.tar.gz"
else
    cp -f "$TAR_SRC" "$MODULE_DIR/rootfs.tar.gz"
fi

cd "$MODULE_DIR"
chmod +x customize.sh service.sh action.sh uninstall.sh scripts/*.sh
cp -f rootfs.tar.gz "$OUTPUT_DIR/rootfs.tar.gz"
HAS_OVERLAY=0
if [ -d "$ROOT_DIR/rootfs-overlay" ] && [ -n "$(find "$ROOT_DIR/rootfs-overlay" -mindepth 1 ! -name ".gitkeep" 2>/dev/null)" ]; then
    cp -af "$ROOT_DIR/rootfs-overlay" "$MODULE_DIR/"
    python3 "$ROOT_DIR/tools/align-full-overlay-metadata.py" \
        "$TAR_SRC" "$MODULE_DIR/rootfs-overlay" "$MODULE_DIR/rootfs-overlay-metadata.txt"
    HAS_OVERLAY=1
fi
# zip 默认更新会保留已删除的旧条目；先移除旧产物，避免退役预装插件被带回。
python3 -c "from pathlib import Path; Path('$OUTPUT_DIR/dsha_ksu_native_full.zip').unlink(missing_ok=True)"
if [ "$HAS_OVERLAY" = "1" ]; then
    zip -r -0 "$OUTPUT_DIR/dsha_ksu_native_full.zip" META-INF module.prop customize.sh service.sh action.sh uninstall.sh scripts rootfs.tar.gz rootfs-overlay rootfs-overlay-metadata.txt >/dev/null
    rm -rf "$MODULE_DIR/rootfs-overlay" 2>/dev/null || true
    python3 -c "from pathlib import Path; Path('rootfs-overlay-metadata.txt').unlink(missing_ok=True)"
else
    zip -r -0 "$OUTPUT_DIR/dsha_ksu_native_full.zip" META-INF module.prop customize.sh service.sh action.sh uninstall.sh scripts rootfs.tar.gz >/dev/null
fi
python3 -c "import os; os.remove('rootfs.tar.gz') if os.path.exists('rootfs.tar.gz') else None" 2>/dev/null || rm -f rootfs.tar.gz 2>/dev/null || true
echo "✓ 全内置刷机包已生成: $OUTPUT_DIR/dsha_ksu_native_full.zip"
ls -lh "$OUTPUT_DIR/dsha_ksu_native_full.zip"
