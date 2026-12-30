# Installed by the Termux app: use the ssh-agent that holds keys unlocked by the SSH connection
# manager, so plain `ssh`, `scp`, `git` and `rsync` in the shell can use them too.
if [ -z "$SSH_AUTH_SOCK" ] && [ -S "@TERMUX_PREFIX@/var/run/termux-app-ssh-agent.sock" ]; then
	export SSH_AUTH_SOCK="@TERMUX_PREFIX@/var/run/termux-app-ssh-agent.sock"
fi
