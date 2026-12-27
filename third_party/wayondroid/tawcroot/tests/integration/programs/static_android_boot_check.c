/* What Android 13's ueventd, system_server and logging need from an init session on phones that
 * are stricter or looser than the one VOS was made on. Exits 42 when all of it holds. Run by
 * scripts/test_engine.sh as an ordinary user, like an app. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/netlink.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

static int fail(const char *what)
{
	printf("FAILED: %s (%s)\n", what, strerror(errno));
	return 1;
}

int main(void)
{
	/* The phone's own hotplug events never reach the guest, even if the phone lets an app listen */
	int s = socket(AF_NETLINK, SOCK_DGRAM | SOCK_CLOEXEC, NETLINK_KOBJECT_UEVENT);
	if (s < 0) return fail("uevent socket");
	int domain = 0;
	socklen_t len = sizeof domain;
	if (getsockopt(s, SOL_SOCKET, SO_DOMAIN, &domain, &len)) return fail("SO_DOMAIN");
	if (domain == AF_NETLINK) return fail("the uevent socket is the phone's");

	/* ueventd gives up when a forced buffer is refused */
	int size = 16 * 1024 * 1024;
	if (setsockopt(s, SOL_SOCKET, SO_RCVBUFFORCE, &size, sizeof size)) return fail("SO_RCVBUFFORCE");

	/* Two programs that log do not write over each other */
	int a = open("/dev/kmsg", O_WRONLY), b = open("/dev/kmsg", O_WRONLY);
	if (a < 0 || b < 0) return fail("open /dev/kmsg");
	if (write(a, "one\n", 4) != 4 || write(b, "two\n", 4) != 4) return fail("write /dev/kmsg");
	char text[16] = "";
	int r = open("/dev/kmsg", O_RDONLY);
	if (read(r, text, sizeof text - 1) != 8 || strcmp(text, "one\ntwo\n")) return fail("/dev/kmsg lost a line");

	/* system_server (uid 1000) kills group 0 for an app that is gone: that is its own group */
	pid_t pid = fork();
	if (pid == 0) {
		setpgid(0, 0);
		if (setresuid(1000, 1000, 1000)) _exit(2);
		_exit(kill(0, SIGKILL) == -1 && errno == ESRCH ? 0 : 3);
	}
	int st = 0;
	if (waitpid(pid, &st, 0) != pid || !WIFEXITED(st) || WEXITSTATUS(st)) return fail("kill(0) by system_server");
	return 42;
}
