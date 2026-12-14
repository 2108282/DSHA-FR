#!/bin/bash
# DSHA: 一键自愈与修复全部内置插件与第三方插件的依赖符号链接
# 在 Linux 容器内原生运行，确保路径 100% 正确，彻底根除 ERR_MODULE_NOT_FOUND
set -e
TARGET="/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai"

# 恢复时只补缺失链接，已有入口可能来自归档或工作区。
link_plugin() {
  if [ "${DSHA_RESTORE_LINKS_ONLY:-0}" = 1 ] && [ -e "$2" ]; then
    return 0
  fi
  ln -sfn "$1" "$2"
}

# 1. 修复 /root/.dsh/plugin-src/* 下的所有第三方插件 (如 dsh-agy, @easytz/dsh-git)
if [ -d "/root/.dsh/plugin-src" ]; then
  for p in /root/.dsh/plugin-src/*; do
    [ -d "$p" ] || continue
    name=$(basename "$p")
    # 内置固有插件有专属单源底层，严禁从 plugin-src 建立覆盖软链
    if [ "$name" = "dsh-device-shell-guide" ] || [ "$name" = "dsh-task-notifier" ] || [ "$name" = "dsh-status-overlay" ] || [ "$name" = "dsh-mobile-lite" ] || [ "$name" = "dsh-classic-chat" ] || [ "$name" = "dsh-quickchat-gesture" ]; then
      continue
    fi
    
    # 支持 @scope 组织命名空间包 (如 @easytz/dsh-git)
    if [[ "$name" == @* ]]; then
      # 如果父级是软链，必须先拔除，恢复为物理目录
      [ -L "/usr/local/lib/node_modules/$name" ] && unlink "/usr/local/lib/node_modules/$name" 2>/dev/null || true
      [ -L "/root/.dsh/profiles/web/node_modules/$name" ] && unlink "/root/.dsh/profiles/web/node_modules/$name" 2>/dev/null || true
      mkdir -p "/usr/local/lib/node_modules/$name"
      mkdir -p "/root/.dsh/profiles/web/node_modules/$name"
      
      for sub_p in "$p"/*; do
        [ -d "$sub_p" ] || continue
        sub_name=$(basename "$sub_p")
        [ -f "$sub_p/package.json" ] || continue
        link_plugin "$sub_p" "/usr/local/lib/node_modules/$name/$sub_name"
        link_plugin "$sub_p" "/root/.dsh/profiles/web/node_modules/$name/$sub_name"
        if [ -L "$sub_p/node_modules/@deepseek-ai" ]; then
          unlink "$sub_p/node_modules/@deepseek-ai" 2>/dev/null || true
        fi
        echo "Fixed scoped plugin: $name/$sub_name"
      done
      continue
    fi

    # 普通非 scope 插件
    link_plugin "$p" "/usr/local/lib/node_modules/$name"
    mkdir -p "/root/.dsh/profiles/web/node_modules"
    link_plugin "$p" "/root/.dsh/profiles/web/node_modules/$name"
    if [ -L "$p/node_modules/@deepseek-ai" ]; then
      unlink "$p/node_modules/@deepseek-ai" 2>/dev/null || true
    fi
    echo "Fixed third-party plugin: $name"
  done
fi

# 2. 修复 /root/dsha-* 内置插件
for p in /root/dsha-*; do
  [ -d "$p" ] || continue
  bname=$(basename "$p")
  if [ "$bname" = "dsha-repo" ] || [ "$bname" = "dsha-builtin.txt" ] || [ "$bname" = "dsha-device-shell-guide-installed" ] || [ "$bname" = "dsha-status-overlay-installed" ] || [ "$bname" = "dsha-task-notifier-installed" ] || [ "$bname" = "dsha-web-mobile-installed" ]; then
    continue
  fi
  name="dsh-${bname#dsha-}"
  link_plugin "$p" "/usr/local/lib/node_modules/$name"
  mkdir -p "/root/.dsh/profiles/web/node_modules"
  link_plugin "$p" "/root/.dsh/profiles/web/node_modules/$name"
  if [ -L "$p/node_modules/@deepseek-ai" ]; then
    unlink "$p/node_modules/@deepseek-ai" 2>/dev/null || true
  fi
  echo "Fixed builtin plugin: $name"
done

# 2.1 确保核心移动端独立插件标准软链接（单源绑定 /root/<name>，不回退 plugin-src）
for cp in dsh-mobile-lite dsh-classic-chat dsh-quickchat-gesture; do
  tgt="/root/$cp"
  if [ -d "$tgt" ]; then
    link_plugin "$tgt" "/usr/local/lib/node_modules/$cp"
    mkdir -p "/root/.dsh/profiles/web/node_modules"
    link_plugin "$tgt" "/root/.dsh/profiles/web/node_modules/$cp"
    echo "Fixed core plugin: $cp (-> $tgt)"
  fi
done

# 3. 自动应用第三方插件兼容增强与设置开关补丁（更新后自愈）
if [ -f "/root/.dsh/dsha-plugin-compat.sh" ]; then
  /bin/bash /root/.dsh/dsha-plugin-compat.sh
fi

echo "HEAL_ALL_PLUGINS_OK"
