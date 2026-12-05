#!/usr/bin/env bash
set -euo pipefail
umask 077

# 两个部署脚本都内置以下共用逻辑，修改时需同步。
# 共用部署逻辑开始。
SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
STAGE=
INIT_DIR=

die() { printf '%s\n' "$*" >&2; exit 1; }
exists() { [[ -e $1 || -L $1 ]]; }

require_tools() {
    local tool
    for tool; do command -v "$tool" >/dev/null || die "缺少命令 $tool"; done
}

plain_file() {
    if exists "$1"; then [[ -f $1 && ! -L $1 ]] || die "需要普通文件 $1"; fi
}

plain_dir() {
    if exists "$1"; then [[ -d $1 && ! -L $1 ]] || die "需要普通目录 $1"; fi
}

check_install_directory() (
    shopt -s dotglob nullglob
    local entry
    for entry in "$SCRIPT_DIR"/*; do
        case ${entry##*/} in
            worldrelay-user.sh|worldrelay-sudo.sh|worldrelay-account.txt|worldrelay-user-install.txt|\
            worldrelay-server|worldrelay-server.jar|worldrelay-admin|worldrelay-linux-x64.tar.gz|worldrelay-linux-arm64.tar.gz|\
            worldrelay-server-linux-x64|worldrelay-server-linux-arm64|worldrelay-admin-linux-x64|worldrelay-admin-linux-arm64|\
            worldrelay-jar-linux-x64.tar.gz|worldrelay-jar-linux-arm64.tar.gz|.worldrelay-installing|.worldrelay-write.*)
                plain_file "$entry" ;;
            server.properties|server.log|server.pid|README.md|ADMIN.md|SHA256SUMS)
                [[ -f $SCRIPT_DIR/worldrelay-user-install.txt || -f $SCRIPT_DIR/worldrelay-server || -f $SCRIPT_DIR/worldrelay-admin ]] \
                    || die "脚本目录中有未登记的文件 $entry"
                plain_file "$entry" ;;
            data|state|licenses|.worldrelay-init.*)
                [[ -f $SCRIPT_DIR/worldrelay-user-install.txt || -f $SCRIPT_DIR/worldrelay-server ]] \
                    || die "脚本目录中有未登记的目录 $entry"
                plain_dir "$entry" ;;
            *) die "请把部署脚本放到只存放 WorldRelay 文件的目录。发现 $entry" ;;
        esac
    done
)

lock_directory() {
    require_tools flock
    exec {lock_fd}<"$1"
    flock -n "$lock_fd" || die '已有 WorldRelay 运维操作在运行。'
}

cleanup() {
    [[ -z $STAGE ]] || rm -rf --one-file-system -- "$STAGE"
    [[ -z $INIT_DIR ]] || rm -rf --one-file-system -- "$INIT_DIR"
}

# 先写同目录临时文件，再原子替换，目标总是旧文件或完整的新文件。
write_file() {
    local target=$1 mode=$2 temporary
    plain_file "$target"
    temporary=$(mktemp -- "${target%/*}/.worldrelay-write.XXXXXXXX")
    cat >"$temporary"
    chmod "$mode" -- "$temporary"
    mv -fT -- "$temporary" "$target"
}

prompt() {
    printf '%s ' "$1" >&2
    IFS= read -r "$2"
}

prompt_release() {
    local answer default_edition=native default_name=原生
    while :; do
        prompt '输入服务端 Release 版本或标签（如 0.5.0 或 server-0.5.0）>' answer || die '已取消操作。'
        case $answer in
            server-v*) RELEASE_TAG=$answer; RELEASE_VERSION=${answer#server-v} ;; # 已发布的旧版本
            server-*) RELEASE_TAG=$answer; RELEASE_VERSION=${answer#server-} ;;
            *) RELEASE_TAG=server-$answer; RELEASE_VERSION=$answer ;;
        esac
        if [[ $RELEASE_VERSION =~ ^[0-9][A-Za-z0-9._-]*$ ]]; then break; fi
        printf '%s\n' '请输入有效的 Release 版本。' >&2
    done
    if [[ -f $DEPLOY_DIR/worldrelay-server.jar ]]; then default_edition=jar; default_name=JAR; fi
    while :; do
        prompt "选择程序版本（1 原生，2 JAR，回车使用 $default_name）>" answer || die '已取消操作。'
        case $answer in
            '') RELEASE_EDITION=$default_edition; break ;;
            1) RELEASE_EDITION=native; break ;;
            2) RELEASE_EDITION=jar; break ;;
            *) printf '%s\n' '请输入 1 或 2。' >&2 ;;
        esac
    done
    RELEASE_URL=https://github.com/EmptyDreams/WorldRelay/releases/download/$RELEASE_TAG
    printf '%s\n' '1. GitHub 直连（默认）' '2. GH-Proxy（gh-proxy.org）' '3. 手动填写镜像地址' >&2
    while :; do
        prompt '选择下载来源（回车直连）>' answer || die '已取消操作。'
        case $answer in
            ''|1) return ;;
            2) RELEASE_URL=https://gh-proxy.org/$RELEASE_URL; return ;;
            3) break ;;
            *) printf '%s\n' '请输入 1、2 或 3。' >&2 ;;
        esac
    done
    printf '%s\n' '填写包含组合包和 SHA256SUMS 的目录，或填写以 .tar.gz 结尾的组合包链接。' >&2
    printf '目录示例\n  https://mirror.example/%s\n' "$RELEASE_URL" >&2
    while :; do
        prompt '输入镜像地址 >' RELEASE_URL || die '已取消操作。'
        case $RELEASE_URL in
            http://?*|https://?*) return ;;
            *) printf '%s\n' '请输入 HTTP(S) 地址。' >&2 ;;
        esac
    done
}

download_release() {
    require_tools curl tar sha256sum awk rrsync rsync
    local arch asset url base digest file
    case $(uname -m) in
        x86_64) arch=x64 ;;
        aarch64|arm64) arch=arm64 ;;
        *) die '只支持 x64 和 ARM64。' ;;
    esac
    asset=worldrelay-linux-$arch.tar.gz
    if [[ $RELEASE_EDITION == jar ]]; then
        asset=worldrelay-jar-linux-$arch.tar.gz
        local java_version java_command=${JAVA_HOME:+$JAVA_HOME/bin/}java
        java_version=$(run_as_owner "$java_command" -version 2>&1) || die 'JAR 版需要 Java 21 或更高版本。'
        [[ $java_version =~ version[[:space:]]+\"([0-9]+) && ${BASH_REMATCH[1]} -ge 21 ]] || die 'JAR 版需要 Java 21 或更高版本。'
    fi
    base=${RELEASE_URL%/}
    if [[ $base == *.tar.gz ]]; then
        [[ ${base##*/} == "$asset" ]] || die "软件包应为 $asset"
        url=$base
        base=${base%/*}
    else
        url=$base/$asset
    fi
    STAGE=$(mktemp -d)
    local -a download=(curl --fail --location --silent --show-error --retry 2 --proto '=http,https' --proto-redir '=http,https')
    "${download[@]}" --output "$STAGE/$asset" -- "$url"
    "${download[@]}" --output "$STAGE/SHA256SUMS" -- "$base/SHA256SUMS"
    digest=$(awk -v name="$asset" '$2 == name || $2 == "*" name { print $1; count++ } END { if (count != 1) exit 1 }' "$STAGE/SHA256SUMS") \
        || die "SHA256SUMS 中需要恰好一条 $asset 的摘要。"
    [[ $digest =~ ^[[:xdigit:]]{64}$ ]] || die '软件包摘要格式无效。'
    printf '%s  %s\n' "$digest" "$asset" | (cd -- "$STAGE" && sha256sum --check --strict -)
    release_files=(worldrelay-server worldrelay-admin)
    if [[ $RELEASE_EDITION == jar ]]; then release_files+=(worldrelay-server.jar); fi
    for file in "${release_files[@]}"; do
        # 仅读取已知成员的内容，归档中的路径、权限和符号链接均不落盘。
        tar -xOzf "$STAGE/$asset" -- "$file" >"$STAGE/$file"
        [[ -s $STAGE/$file ]] || die "软件包成员为空 $file"
    done
}

install_programs() {
    local file mode
    for file in "${release_files[@]}"; do
        mode=755
        if [[ $file == *.jar ]]; then mode=644; fi
        write_file "$DEPLOY_DIR/$file" "$mode" <"$STAGE/$file"
    done
    if [[ $RELEASE_EDITION == native ]]; then rm -f -- "$DEPLOY_DIR/worldrelay-server.jar"; fi
}

initialize_deployment() {
    local config=$DEPLOY_DIR/server.properties mode=${1:-600} rrsync_path
    plain_file "$config"
    if [[ ! -e $config ]]; then
        INIT_DIR=$(mktemp -d -- "$DEPLOY_DIR/.worldrelay-init.XXXXXXXX")
        prepare_init_dir
        (cd -- "$INIT_DIR" && run_as_owner "$DEPLOY_DIR/worldrelay-server" --config)
        plain_file "$INIT_DIR/server.properties"
        rrsync_path=$(command -v rrsync)
        # Properties 中的反斜杠需要转义；awk 直接读环境以保留路径字符。
        run_as_owner env "RR_PATH=${rrsync_path//\\/\\\\}" awk '/^ssh\.rrsync-command=/ { print "ssh.rrsync-command=" ENVIRON["RR_PATH"]; next } { print }' \
            "$INIT_DIR/server.properties" >"$STAGE/server.properties"
        [[ -s $STAGE/server.properties ]] || die '初始化未生成 server.properties。'
        write_file "$config" "$mode" <"$STAGE/server.properties"
    fi
    (cd -- "$DEPLOY_DIR" && run_as_owner "$DEPLOY_DIR/worldrelay-server" --config)
    if [[ -n $INIT_DIR ]]; then
        rm -rf --one-file-system -- "$INIT_DIR"
        INIT_DIR=
    fi
}

remove_programs() {
    rm -f -- "$DEPLOY_DIR/worldrelay-server" "$DEPLOY_DIR/worldrelay-server.jar" "$DEPLOY_DIR/worldrelay-admin"
}

confirm_uninstall() {
    local answer
    printf '%s\n' "$1"
    prompt '键入 YES 确认卸载 >' answer && [[ $answer == YES ]] || die '已取消卸载。'
}

prepare_operation() {
    INSTALLING=$DEPLOY_DIR/.worldrelay-installing
    plain_file "$INSTALLING"
    if [[ -f $INSTALLING ]]; then
        RESUME_STATE=$(<"$INSTALLING")
        [[ $RESUME_STATE == running || $RESUME_STATE == stopped ]] || die '安装恢复记录无效。'
    else
        RESUME_STATE=stopped
        if server_running; then RESUME_STATE=running; fi
        printf '%s\n' "$RESUME_STATE" | write_file "$INSTALLING" 644
    fi
    stop_server
}

finish_operation() {
    rm -f -- "$INSTALLING"
    if [[ $RESUME_STATE == running ]]; then start_server; fi
}

require_runnable() {
    plain_file "$DEPLOY_DIR/worldrelay-server"
    plain_file "$DEPLOY_DIR/server.properties"
    ! exists "$DEPLOY_DIR/.worldrelay-installing" || die '安装或更新未完成，请在菜单中重新选择该操作。'
    [[ -x $DEPLOY_DIR/worldrelay-server && -f $DEPLOY_DIR/server.properties ]] || die '请先完成安装。'
}

run_menu() {
    local title=$1 handler=$2 choice action status
    while :; do
        printf '\n'
        printf '%s\n' "$title" '1. 安装并初始化' '2. 启动' '3. 重启' '4. 停机' '5. 卸载' '6. 更新' '7. 启动管理器' '0. 退出'
        prompt '选择操作 >' choice || return 0
        case $choice in
            0) return 0 ;;
            1) action=install ;;
            2) action=start ;;
            3) action=restart ;;
            4) action=stop ;;
            5) action=uninstall ;;
            6) action=update ;;
            7) action=admin ;;
            *) printf '%s\n' '无效选项，请重选。' >&2; continue ;;
        esac
        # 每次操作独立持锁和清理。子进程遇到错误即退出，菜单仍可继续使用。
        set +e
        (set -e; "$handler" "$action")
        status=$?
        set -e
        if (( status != 0 )); then printf '操作未完成（退出码 %s）。\n' "$status" >&2; fi
    done
}
# 共用部署逻辑结束。

DEPLOY_DIR=$SCRIPT_DIR

run_as_owner() { "$@"; }
prepare_init_dir() { :; }

# /proc 的 comm 可能含空格和括号，先切掉到最后一个右括号的前缀。
process_start() {
    local stat
    local -a fields
    IFS= read -r stat 2>/dev/null <"/proc/$1/stat" || return 1
    read -r -a fields <<<"${stat##*) }"
    [[ ${fields[19]:-} =~ ^[0-9]+$ ]] || return 1
    if [[ ${fields[0]} == Z ]]; then printf 'zombie\n'; else printf '%s\n' "${fields[19]}"; fi
}

server_running() {
    local pid boot started extra actual cwd
    plain_file "$PID_FILE"
    [[ -f $PID_FILE ]] || return 1
    read -r pid boot started extra <"$PID_FILE" || die '无法读取进程记录。'
    [[ $pid =~ ^[1-9][0-9]*$ ]] || die '进程记录无效。'
    if [[ -z $boot && ! -d /proc/$pid ]]; then return 1; fi
    [[ $boot =~ ^[0-9a-f-]{36}$ && $started =~ ^[0-9]+$ && -z $extra ]] || die '进程记录无效。旧方式启动的服务请先按原方式停机。'
    [[ $boot == "$(</proc/sys/kernel/random/boot_id)" && -d /proc/$pid ]] || return 1
    actual=$(process_start "$pid") || { [[ ! -d /proc/$pid ]] || ! kill -0 "$pid" 2>/dev/null || die '无法确认服务进程。'; return 1; }
    [[ $actual == "$started" ]] || return 1
    if ! cwd=$(readlink -- "/proc/$pid/cwd"); then
        [[ $(process_start "$pid" || true) != "$started" ]] || die '无法确认服务进程目录。'
        return 1
    fi
    [[ $cwd == "$DEPLOY_DIR" ]] || die '进程记录指向其他目录。'
    running_pid=$pid
}

start_server() {
    require_runnable
    if server_running; then printf '服务已启动（PID %s）。\n' "$running_pid"; return; fi
    plain_file "$DEPLOY_DIR/server.log"
    (
        trap '' HUP
        cd -- "$DEPLOY_DIR"
        pid=$BASHPID
        started=$(process_start "$pid") || die '无法取得新服务进程的启动时间。'
        printf '%s %s %s\n' "$pid" "$(</proc/sys/kernel/random/boot_id)" "$started" | write_file "$PID_FILE" 600
        exec {lock_fd}<&-
        exec nohup ./worldrelay-server
    ) >>"$DEPLOY_DIR/server.log" 2>&1 </dev/null &
    local pid=$! attempt
    for ((attempt=0; attempt<30; attempt++)); do
        sleep 0.1
        kill -0 "$pid" 2>/dev/null || break
        if server_running && [[ $running_pid == "$pid" ]]; then
            printf '服务已启动（PID %s）。日志 %s/server.log\n' "$pid" "$DEPLOY_DIR"
            return
        fi
    done
    die "启动未确认，请查看 $DEPLOY_DIR/server.log。"
}

stop_server() {
    if server_running; then
        local pid=$running_pid attempt
        if ! kill -TERM "$pid" 2>/dev/null && server_running; then die '无法发送停机信号。'; fi
        for ((attempt=0; attempt<600; attempt++)); do
            if ! server_running; then break; fi
            sleep 0.1
        done
        if server_running; then die '停机超时，请等待服务退出后重试。'; fi
    fi
    rm -f -- "$PID_FILE"
}

user_uninstall() {
    local choice
    printf '%s\n' '1. 删除程序，保留配置和数据' '2. 删除程序、配置和数据' '0. 返回'
    prompt '选择卸载方式 >' choice || die '已取消卸载。'
    case $choice in
        0) return ;;
        1) confirm_uninstall "将删除 $DEPLOY_DIR 下的程序。" ;;
        2) confirm_uninstall "将删除 $DEPLOY_DIR 下的程序、server.properties、data、state 和日志。请确认备份。" ;;
        *) die '无效的卸载方式。' ;;
    esac
    stop_server
    remove_programs
    rm -f -- "$DEPLOY_DIR/.worldrelay-installing"
    if [[ $choice == 2 ]]; then
        rm -rf --one-file-system -- "$DEPLOY_DIR/data" "$DEPLOY_DIR/state" "$DEPLOY_DIR"/.worldrelay-init.*
        rm -f -- "$DEPLOY_DIR/server.properties" "$DEPLOY_DIR/server.log" "$MARKER" "$DEPLOY_DIR"/.worldrelay-write.*
    fi
}

user_operation() {
    local action=$1
    lock_directory "$SCRIPT_DIR"
    trap cleanup EXIT
    PID_FILE=$DEPLOY_DIR/server.pid
    MARKER=$DEPLOY_DIR/worldrelay-user-install.txt
    plain_file "$MARKER"
    case $action in
        install|update)
            if [[ $action == install ]]; then check_install_directory; fi
            if [[ $action == update && ! -f $MARKER && ! -f $DEPLOY_DIR/server.properties ]]; then die '请先安装。'; fi
            prompt_release
            download_release
            printf 'worldrelay-user\n' | write_file "$MARKER" 600
            prepare_operation
            install_programs
            initialize_deployment
            finish_operation
            printf '已安装 %s。启动前请检查 %s/server.properties。\n' "$RELEASE_VERSION" "$DEPLOY_DIR"
            ;;
        start) start_server ;;
        restart) require_runnable; stop_server; start_server ;;
        stop) stop_server ;;
        admin)
            require_runnable
            plain_file "$DEPLOY_DIR/worldrelay-admin"
            [[ -x $DEPLOY_DIR/worldrelay-admin ]] || die '找不到管理器，请重新安装。'
            exec {lock_fd}<&-
            exec "$DEPLOY_DIR/worldrelay-admin"
            ;;
        uninstall)
            [[ -f $MARKER && $(<"$MARKER") == worldrelay-user ]] || die '此目录尚未登记为脚本部署。'
            user_uninstall
            ;;
    esac
}

user_main() {
    (( $# == 0 )) || die '请直接运行 bash worldrelay-user.sh，通过菜单选择操作。'
    (( EUID != 0 )) || die '普通部署请使用普通账户运行脚本。'
    [[ $(uname -s) == Linux ]] || die '部署脚本需要 Linux。'
    run_menu 'WorldRelay 普通账户部署' user_operation
}

user_main "$@"
