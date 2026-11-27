#!/bin/bash
# 双击运行：打开多智能体交易模拟平台的图形界面（macOS）
# JDK 自动探测顺序：JAVA_HOME → ~/java/jdk-25+ → /Library/Java → PATH 中的 java
cd "$(dirname "$0")"

find_java() {
    local c v
    local candidates=()
    [ -n "$JAVA_HOME" ] && candidates+=("$JAVA_HOME/bin/java")
    candidates+=(
        "$HOME"/java/jdk-2[5-9]*/Contents/Home/bin/java
        "$HOME"/java/jdk-3[0-9]*/Contents/Home/bin/java
        /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java
        "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java
    )
    c="$(command -v java 2>/dev/null)" && candidates+=("$c")
    for c in "${candidates[@]}"; do
        [ -x "$c" ] || continue
        v="$("$c" -version 2>&1 | awk -F'"' '/version/ {split($2, a, "."); print (a[1] == "1") ? a[2] : a[1]; exit}')"
        [ -n "$v" ] && [ "$v" -ge 25 ] 2>/dev/null && { echo "$c"; return 0; }
    done
    return 1
}

JAVA_EXE="$(find_java)"
if [ -z "$JAVA_EXE" ]; then
    echo "未找到 JDK 25 及以上版本。"
    echo "请安装 Temurin JDK 25（https://adoptium.net）后重试，"
    echo "或设置 JAVA_HOME 指向 JDK 25 的安装目录。"
    read -r -p "按回车键退出..." _
    exit 1
fi

exec "$JAVA_EXE" \
    -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    --module-path lib/mac --add-modules javafx.controls,javafx.fxml \
    --enable-native-access=javafx.graphics \
    -cp target/classes com.trading.ui.TradingPlatformApplication
