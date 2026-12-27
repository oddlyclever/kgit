#!/bin/sh
# A real SSH server for kgit-ssh's tests, on this computer alone and run by whoever runs the tests: sshd on 127.0.0.1,
# with keys, settings and known hosts of its own, all made in one folder and used by nothing else. The person's own
# ~/.ssh is neither read nor written.
#
#   server.sh keys <folder>            makes the keys a client signs in with
#   server.sh serve <folder> <port>    makes the rest, prints "ready", and serves until its input closes; uses two ports
#   server.sh config <folder> <port>   makes only the settings, for a client on another computer: make its keys there, put
#                                      their .pub files in the server's <folder>/theirs before it serves, copy its
#                                      known_hosts back, and give both ports a way to this computer
#
# Each host in <folder>/config is a case, named for what happens there. What the person's home would hold is given to
# ssh with -F <folder>/config.
set -eu
what=$1
dir=$2
port=${3:-0}
# A shell on Windows says /c/..., which ssh.exe does not know.
command -v cygpath >/dev/null 2>&1 && named=$(cygpath -m "$dir") || named=$dir

key() {
    [ -f "$dir/$1" ] || ssh-keygen -q -t ed25519 -N "$2" -C "kgit test $1" -f "$dir/$1"
}

keys() {
    mkdir -p "$dir"
    chmod 700 "$dir"
    for name in known loud silent failing stranger; do key "$name" ""; done
    # A passphrase nobody is asked for. It protects nothing: the key is made for one run and opens only this server.
    key locked "for a test"
}

config() {
    [ -f "$dir/known_hosts" ] || { echo "no known_hosts in $dir: serve makes it" >&2; exit 1; }
    host() {
        echo "Host $1"
        echo "    HostKeyAlias $2"
        echo "    IdentityFile \"$named/$3\""
        echo "    Port $4"
    }
    {
        host known known known "$port"
        # A server that allows no GIT_PROTOCOL, as an ordinary one does not.
        host old known known $((port + 1))
        host unknown never-met known "$port"
        host changed changed known "$port"
        host stranger known stranger "$port"
        host locked known locked "$port"
        host agent known locked.pub "$port"
        echo "    IdentityAgent \"$named/agent\""
        host loud known loud "$port"
        host silent known silent "$port"
        host failing known failing "$port"
        # Reached through another host, by a program ssh starts itself.
        host far known known "$port"
        echo "    ProxyCommand ssh -F \"$named/config\" -W %h:%p known"
        host nobody known known 1
        echo "Host *"
        echo "    HostName 127.0.0.1"
        echo "    User ${KGIT_SSH_USER:-$(id -un)}"
        echo "    UserKnownHostsFile \"$named/known_hosts\""
        echo "    GlobalKnownHostsFile \"$named/none\""
        echo "    IdentitiesOnly yes"
        echo "    IdentityAgent none"
        echo "    StrictHostKeyChecking ask"
    } > "$dir/config"
}

serve() {
    keys
    dir=$(cd "$dir" && pwd -P)
    named=$dir
    key host ""
    key other ""
    {
        echo "known $(cut -d' ' -f1,2 "$dir/host.pub")"
        echo "changed $(cut -d' ' -f1,2 "$dir/other.pub")"
    } > "$dir/known_hosts"
    # More than any pipe holds, on the error stream, before git's command is run.
    said='i=0; while [ $i -lt 4000 ]; do echo "a line of what a server may say, one hundred or so characters long, on its error stream, number $i" >&2; i=$((i+1)); done'
    for from in "$dir" "$dir/theirs"; do
        [ -d "$from" ] || continue
        cat "$from/known.pub" "$from/locked.pub"
        echo "command=\"sh '$dir/loud.sh'\" $(cat "$from/loud.pub")"
        echo "command=\"sleep 60\" $(cat "$from/silent.pub")"
        echo "command=\"echo it is closed today >&2; exit 3\" $(cat "$from/failing.pub")"
    done > "$dir/authorized_keys"
    printf '%s\nexec sh -c "$SSH_ORIGINAL_COMMAND"\n' "$said" > "$dir/loud.sh"
    config

    repositories=$dir/repositories
    mkdir -p "$repositories"
    export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
    export GIT_AUTHOR_NAME=A GIT_AUTHOR_EMAIL=a@example.com GIT_COMMITTER_NAME=A GIT_COMMITTER_EMAIL=a@example.com
    git init -q -b main "$dir/work"
    for i in 1 2 3; do
        echo "note $i" > "$dir/work/note$i.txt"
        git -C "$dir/work" add .
        git -C "$dir/work" commit -q -m "Note $i"
    done
    git clone -q --bare "$dir/work" "$repositories/notes.git"
    # A name a shell would split, or run.
    git clone -q --bare "$dir/work" "$repositories/it's \$(a) note.git"

    servers=
    trap 'kill $servers 2>/dev/null || true' EXIT INT TERM
    # An agent of its own, holding the key with the passphrase, which ssh-add takes from a program rather than a person.
    printf '#!/bin/sh\necho "for a test"\n' > "$dir/ask.sh"
    chmod 700 "$dir/ask.sh"
    rm -f "$dir/agent"
    ssh-agent -D -a "$dir/agent" > /dev/null &
    servers=$!
    tries=0
    until [ -S "$dir/agent" ] || [ $tries -ge 50 ]; do tries=$((tries + 1)); sleep 0.1; done
    SSH_AUTH_SOCK=$dir/agent SSH_ASKPASS=$dir/ask.sh SSH_ASKPASS_REQUIRE=force DISPLAY=none ssh-add -q "$dir/locked" < /dev/null 2> /dev/null

    # By its full path, as it asks.
    sshd=$(PATH=$PATH:/usr/sbin command -v sshd)
    for each in "$port yes" "$((port + 1)) no"; do
        set -- $each
        {
            echo "Port $1"
            echo "ListenAddress 127.0.0.1"
            echo "HostKey \"$dir/host\""
            echo "AuthorizedKeysFile \"$dir/authorized_keys\""
            echo "PidFile none"
            echo "StrictModes no"
            echo "UsePAM no"
            echo "PasswordAuthentication no"
            echo "KbdInteractiveAuthentication no"
            echo "MaxStartups 100:30:200"
            [ "$2" = no ] || echo "AcceptEnv GIT_PROTOCOL"
        } > "$dir/sshd$1"
        # From OpenSSH 9.8 a client that fails to sign in is then refused for a while, and here some fail on purpose.
        cp "$dir/sshd$1" "$dir/sshd$1.lenient"
        echo "PerSourcePenalties no" >> "$dir/sshd$1.lenient"
        ! "$sshd" -t -f "$dir/sshd$1.lenient" 2> /dev/null || mv "$dir/sshd$1.lenient" "$dir/sshd$1"
        "$sshd" -D -e -f "$dir/sshd$1" 2> "$dir/sshd$1.log" &
        servers="$servers $!"
    done
    tries=0
    until ssh -F "$dir/config" -o BatchMode=yes known true 2>/dev/null && ssh -F "$dir/config" -o BatchMode=yes old true 2>/dev/null; do
        tries=$((tries + 1))
        [ $tries -lt 50 ] || { cat "$dir"/sshd*.log >&2; exit 1; }
        sleep 0.1
    done
    echo ready
    cat > /dev/null
}

$what
