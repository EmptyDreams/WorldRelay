#!/usr/bin/env bash
set -euo pipefail

directory=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
if [[ ! -f $directory/worldrelay-user.sh || -L $directory/worldrelay-user.sh ]]; then
    printf '%s\n' '请将 worldrelay-user.sh 放在此脚本旁边。' >&2
    exit 1
fi
# shellcheck source=worldrelay-user.sh
source "$directory/worldrelay-user.sh"

STATE_DIR=/var/lib/worldrelay-deploy
ACCOUNT_RECORD=$STATE_DIR/account
LOCAL_ACCOUNT=$SCRIPT_DIR/worldrelay-account.txt
UNIT=/etc/systemd/system/worldrelay.service
SSH_CONFIG=/etc/ssh/sshd_config.d/00-worldrelay.conf
SSHD=/usr/sbin/sshd
unset JAVA_HOME  # systemd 使用系统 Java。

valid_account() { [[ $1 =~ ^[a-z_][a-z0-9_-]{0,30}$ && $1 != root ]]; }

load_account() {
    local local_user= extra=
    SERVICE_USER=
    SERVICE_UID=
    plain_file "$LOCAL_ACCOUNT"
    plain_file "$ACCOUNT_RECORD"
    if [[ -f $LOCAL_ACCOUNT ]]; then
        local_user=$(<"$LOCAL_ACCOUNT")
    elif [[ -f $ACCOUNT_RECORD ]] || exists "$UNIT" || exists "$SSH_CONFIG"; then
        prompt '脚本旁的账户记录缺失，请输入此前使用的专用账户名 >' local_user || die '已取消操作。'
    else
        [[ $1 == install ]] || die '请先安装并登记专用账户。'
        prompt '新建的专用账户名（回车使用 worldrelay）>' local_user || die '已取消操作。'
        local_user=${local_user:-worldrelay}
    fi
    valid_account "$local_user" || die '专用账户名无效。'
    SERVICE_USER=$local_user
    if [[ -f $ACCOUNT_RECORD ]]; then
        local registered_user
        [[ $(stat -c %u -- "$ACCOUNT_RECORD") == 0 ]] || die '系统账户登记必须属于 root。'
        read -r registered_user SERVICE_UID extra <"$ACCOUNT_RECORD" || die '无法读取系统账户登记。'
        [[ -z $extra && ( -z $SERVICE_UID || $SERVICE_UID =~ ^[1-9][0-9]*$ ) ]] || die '系统账户登记无效。'
        [[ $registered_user == "$SERVICE_USER" ]] || die '给出的账户名与系统登记不一致。'
    fi
    DEPLOY_DIR=/home/$SERVICE_USER
    MANAGED_HEADER="# WorldRelay deploy: $SERVICE_USER"
    check_home
    check_managed_file "$UNIT"
    check_managed_file "$SSH_CONFIG"
    if [[ ! -f $ACCOUNT_RECORD ]]; then
        if [[ -f $UNIT || -f $SSH_CONFIG ]]; then
            recover_account
            return
        fi
        [[ $1 == install ]] || die '找不到此部署的系统登记，请先安装。'
        if getent passwd "$SERVICE_USER" >/dev/null; then die '该账户已存在，请指定一个新账户名。'; else [[ $? == 2 ]] || die '无法查询系统账户。'; fi
        if getent group "$SERVICE_USER" >/dev/null; then die '同名账户组已存在，请指定另一个名称。'; else [[ $? == 2 ]] || die '无法查询系统账户组。'; fi
        ! exists "$DEPLOY_DIR" || die '新账户的主目录已存在。'
    fi
}

recover_account() {
    # 只有 root 写入的受管服务或 SSH 文件才能证明账户曾由脚本创建。
    # 账户 UID 还必须匹配部署目录，避免接管同名的新账户。
    find_account || die '已登记的专用账户缺失。'
    local path
    for path in .ssh data state; do
        plain_dir "$DEPLOY_DIR/$path"
        [[ -d $DEPLOY_DIR/$path && $(stat -c %u -- "$DEPLOY_DIR/$path") == "$SERVICE_UID" ]] || die '无法从主目录验证专用账户。'
    done
}

save_account() {
    if [[ ! -f $ACCOUNT_RECORD ]]; then
        printf '%s %s\n' "$SERVICE_USER" "$SERVICE_UID" | write_file "$ACCOUNT_RECORD" 600
    fi
    if [[ ! -f $LOCAL_ACCOUNT ]]; then
        printf '%s\n' "$SERVICE_USER" | write_file "$LOCAL_ACCOUNT" 644
    fi
}

check_home() {
    plain_dir "$DEPLOY_DIR"
    if [[ -d $DEPLOY_DIR ]]; then
        [[ $(stat -c %u -- "$DEPLOY_DIR") == 0 && $(realpath -e -- "$DEPLOY_DIR") == "$(realpath -e -- /home)/$SERVICE_USER" ]] \
            || die '专用账户主目录与登记不符。'
    fi
}

find_account() {
    local entry name password uid gid gecos home shell
    if entry=$(getent passwd "$SERVICE_USER"); then
        IFS=: read -r name password uid gid gecos home shell <<<"$entry"
    else
        # 重新查询不存在的账户可恢复到 useradd 或 userdel 中断后的状态。
        [[ $? == 2 && -z $entry ]] || die '无法查询系统账户。'
        return 1
    fi
    [[ $name == "$SERVICE_USER" && $uid =~ ^[1-9][0-9]*$ && $gid =~ ^[1-9][0-9]*$ && $home == "$DEPLOY_DIR" && $shell == /bin/sh ]] \
        || die '系统账户与部署登记不符。'
    [[ -z $SERVICE_UID || $uid == "$SERVICE_UID" ]] || die '专用账户 UID 已变化。'
    SERVICE_UID=$uid
    SERVICE_GID=$gid
}

provision_account() {
    check_home
    if ! find_account; then
        [[ -z $SERVICE_UID ]] && ! exists "$DEPLOY_DIR" || die '已登记的专用账户缺失。'
        local -a group_option=(--user-group)
        # useradd 中断可能已经写入专用组，继续使用这一组创建原计划中的账户。
        if getent group "$SERVICE_USER" >/dev/null; then group_option=(--gid "$SERVICE_USER"); else [[ $? == 2 ]] || die '无法查询系统账户组。'; fi
        useradd --system "${group_option[@]}" --no-create-home --home-dir "$DEPLOY_DIR" --shell /bin/sh --password '*' "$SERVICE_USER"
        find_account || die '新建账户后未能读取账户记录。'
    fi
    printf '%s %s\n' "$SERVICE_USER" "$SERVICE_UID" | write_file "$ACCOUNT_RECORD" 600
    install -d -o root -g root -m 755 -- "$DEPLOY_DIR"
    local path
    for path in .ssh data state; do
        plain_dir "$DEPLOY_DIR/$path"
        install -d -o "$SERVICE_UID" -g "$SERVICE_GID" -m 700 -- "$DEPLOY_DIR/$path"
    done
}

run_as_owner() { runuser -u "$SERVICE_USER" -- "$@"; }
prepare_init_dir() { chown -- "$SERVICE_UID:$SERVICE_GID" "$INIT_DIR"; }

check_managed_file() {
    local header
    plain_file "$1"
    if [[ -f $1 ]]; then
        IFS= read -r header <"$1" || die "无法读取 $1"
        [[ $header == "$MANAGED_HEADER" && $(stat -c %u -- "$1") == 0 ]] || die "文件不属于此部署 $1"
    fi
}

server_running() {
    local status
    [[ -f $UNIT ]] || return 1
    status=$(systemctl show --property=ActiveState --value worldrelay.service) || die '无法查询 systemd 服务。'
    [[ $status == active || $status == activating || $status == reloading ]]
}

stop_server() {
    if [[ -f $UNIT ]]; then systemctl stop worldrelay.service; fi
}

start_server() {
    require_runnable
    [[ -f $UNIT ]] || die '请先运行安装以注册 systemd 服务。'
    systemctl start worldrelay.service
}

install_service() {
    [[ -x $SSHD && -d ${SSH_CONFIG%/*} ]] || die '请先安装 OpenSSH 服务端。'
    # Debian 的 ssh.service 平时由 systemd 创建此目录，独立执行 sshd -t 时也需要它。
    plain_dir /run/sshd
    install -d -o root -g root -m 755 -- /run/sshd
    if ! "$SSHD" -t; then
        # 中断可能遗留尚未验证的受管片段。先撤回它，再检查 OpenSSH 基础配置。
        rm -f -- "$SSH_CONFIG"
        "$SSHD" -t
    fi
    if [[ ! -f $SSH_CONFIG ]]; then
        write_file "$SSH_CONFIG" 644 <<EOF
$MANAGED_HEADER
Match User $SERVICE_USER
    AuthenticationMethods publickey
    PubkeyAuthentication yes
    AuthorizedKeysFile .ssh/authorized_keys
    PasswordAuthentication no
    KbdInteractiveAuthentication no
    PermitTTY no
    DisableForwarding yes
    PermitUserRC no
Match all
EOF
        if ! "$SSHD" -t; then
            rm -f -- "$SSH_CONFIG"
            die 'OpenSSH 拒绝了专用账户配置。'
        fi
    fi
    systemctl enable --now ssh.service
    systemctl reload ssh.service
    write_file "$UNIT" 644 <<EOF
$MANAGED_HEADER
[Unit]
Description=WorldRelay Server
After=network-online.target ssh.service
Wants=network-online.target
ConditionPathExists=!$DEPLOY_DIR/.worldrelay-installing

[Service]
Type=exec
User=$SERVICE_USER
WorkingDirectory=$DEPLOY_DIR
ExecStart=$DEPLOY_DIR/worldrelay-server
Restart=on-failure
RestartSec=5
SuccessExitStatus=143
UMask=0077

[Install]
WantedBy=multi-user.target
EOF
    systemctl daemon-reload
    systemctl enable worldrelay.service
}

sudo_uninstall() {
    local choice
    printf '%s\n' '1. 删除 systemd 服务，保留账户、程序和数据' \
        '2. 删除 systemd 服务和程序，保留账户和数据' '3. 删除服务、程序、数据和专用账户' '0. 返回'
    prompt '选择卸载方式 >' choice || die '已取消卸载。'
    case $choice in
        0) return ;;
        1) confirm_uninstall '将删除 worldrelay.service。' ;;
        2) confirm_uninstall "将删除 worldrelay.service 和 $DEPLOY_DIR 下的程序。" ;;
        3) confirm_uninstall "将删除 worldrelay.service、专用 SSH 配置、账户 $SERVICE_USER 及整个 $DEPLOY_DIR。请确认备份。" ;;
        *) die '无效的卸载方式。' ;;
    esac
    if [[ -f $UNIT ]]; then
        systemctl daemon-reload
        systemctl disable --now worldrelay.service
        rm -f -- "$UNIT"
        systemctl daemon-reload
    fi
    case $choice in
        2) remove_programs ;;
        3)
            if [[ -f $SSH_CONFIG ]]; then
                rm -f -- "$SSH_CONFIG"
                if systemctl is-active --quiet ssh.service; then "$SSHD" -t; systemctl reload ssh.service; fi
            fi
            if find_account; then userdel -- "$SERVICE_USER"; fi
            check_home
            rm -rf --one-file-system -- "$DEPLOY_DIR"
            rm -f -- "$LOCAL_ACCOUNT" "$ACCOUNT_RECORD"
            ;;
    esac
}

sudo_operation() {
    local action=$1
    require_tools systemctl getent runuser stat realpath flock
    case $action in
        install|update)
            if [[ $action == install ]]; then check_install_directory; fi
            require_tools useradd
            [[ -x $SSHD ]] || die '请先安装 OpenSSH 服务端。'
            ;;
    esac
    plain_dir "$STATE_DIR"
    if [[ -d $STATE_DIR ]]; then [[ $(stat -c %u -- "$STATE_DIR") == 0 ]] || die '系统账户登记目录必须属于 root。'; fi
    install -d -o root -g root -m 700 -- "$STATE_DIR"
    lock_directory "$STATE_DIR"
    trap cleanup EXIT
    load_account "$action"
    if [[ $action != install ]] && ! find_account && [[ $action != uninstall ]]; then die '已登记的专用账户缺失。'; fi
    if [[ $action == install || $action == update ]]; then prompt_release; fi
    save_account
    case $action in
        install|update)
            provision_account
            download_release
            if [[ -f $UNIT ]]; then systemctl daemon-reload; fi
            prepare_operation
            install_programs
            initialize_deployment 644
            install_service
            finish_operation
            printf '已安装 %s。启动前请检查 %s/server.properties。\n' "$RELEASE_VERSION" "$DEPLOY_DIR"
            ;;
        start) start_server ;;
        restart) require_runnable; [[ -f $UNIT ]] || die '请先注册服务。'; systemctl restart worldrelay.service ;;
        stop) stop_server ;;
        admin)
            require_runnable
            plain_file "$DEPLOY_DIR/worldrelay-admin"
            [[ -x $DEPLOY_DIR/worldrelay-admin ]] || die '找不到管理器，请重新安装。'
            exec {lock_fd}<&-
            exec runuser -u "$SERVICE_USER" -- "$DEPLOY_DIR/worldrelay-admin"
            ;;
        uninstall) sudo_uninstall ;;
    esac
}

sudo_main() {
    (( $# == 0 )) || die '请直接运行 sudo bash worldrelay-sudo.sh，通过菜单选择操作。'
    (( EUID == 0 )) || die '请用 sudo bash worldrelay-sudo.sh 运行。'
    [[ $(uname -s) == Linux ]] || die '部署脚本需要 Linux。'
    run_menu 'WorldRelay 专用账户部署' sudo_operation
}

sudo_main "$@"
