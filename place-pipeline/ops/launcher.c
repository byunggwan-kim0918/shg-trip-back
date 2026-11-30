/* launchd 수집 작업 실행기. 전체 디스크 접근 권한을 이 파일 하나에만 주려고 bash 대신 둔다.
   ~/shg-collector/bin 아래 스크립트만 실행한다. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <limits.h>

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: shg-collector <script> [args...]\n"); return 2; }
    const char *home = getenv("HOME");
    char dir[PATH_MAX], want[PATH_MAX], real[PATH_MAX];
    if (!home || snprintf(dir, sizeof dir, "%s/shg-collector/bin/", home) >= (int) sizeof dir) return 2;
    if (strchr(argv[1], '/') || snprintf(want, sizeof want, "%s%s", dir, argv[1]) >= (int) sizeof want) return 2;
    if (!realpath(want, real) || strncmp(real, dir, strlen(dir)) != 0) { fprintf(stderr, "not allowed: %s\n", argv[1]); return 2; }
    char *args[argc + 2];
    args[0] = "/bin/bash"; args[1] = real;
    for (int i = 2; i < argc; i++) args[i] = argv[i];
    args[argc] = NULL;
    execv("/bin/bash", args);
    perror("execv");
    return 1;
}
