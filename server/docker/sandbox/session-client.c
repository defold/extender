/*
 * Self-test aid for "extender-sandbox --session": starts the launcher given on the command
 * line, turns the script on stdin into request frames and prints the frames that come back.
 *
 *   session-client LAUNCHER --session [launcher options] < script
 *
 *   spawn ID SHELL COMMAND   run "/bin/sh -c 'SHELL COMMAND'" in the current directory
 *   fsize ID BYTES COMMAND   the same under RLIMIT_FSIZE
 *   kill ID
 *   wait ID                  until the command's exit frame
 *   sleep MILLISECONDS
 *
 * Prints "ready ABI", "out ID <text>", "exit ID STATUS" and, once the script ends and the
 * launcher is gone, "closed STATUS".
 */
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

static int to_launcher = -1;
static int from_launcher = -1;
static uint8_t *in = NULL;
static size_t in_len = 0, in_capacity = 0;
static int launcher_closed = 0;
/* ids below this whose exit frame has been seen, so a wait for one of them returns at once */
#define MAX_TRACKED_ID 65536
static uint8_t exited[MAX_TRACKED_ID];

static void put_u32(uint8_t *out, uint32_t value) {
    out[0] = (uint8_t)(value >> 24);
    out[1] = (uint8_t)(value >> 16);
    out[2] = (uint8_t)(value >> 8);
    out[3] = (uint8_t)value;
}

static uint32_t get_u32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

struct buffer {
    uint8_t *data;
    size_t len, capacity;
};

static void append(struct buffer *b, const void *data, size_t len) {
    if (b->len + len > b->capacity) {
        b->capacity = (b->len + len) * 2;
        b->data = realloc(b->data, b->capacity);
        if (b->data == NULL) {
            exit(3);
        }
    }
    memcpy(b->data + b->len, data, len);
    b->len += len;
}

static void append_u32(struct buffer *b, uint32_t value) {
    uint8_t raw[4];
    put_u32(raw, value);
    append(b, raw, 4);
}

static void append_str(struct buffer *b, const char *str) {
    append_u32(b, (uint32_t)strlen(str) + 1);
    append(b, str, strlen(str) + 1);
}

static void send_request(uint8_t type, uint32_t id, const struct buffer *payload) {
    struct buffer frame = {0};
    append_u32(&frame, (uint32_t)(payload ? payload->len : 0) + 5);
    append(&frame, &type, 1);
    append_u32(&frame, id);
    if (payload != NULL) {
        append(&frame, payload->data, payload->len);
    }
    for (size_t done = 0; done < frame.len;) {
        ssize_t n = write(to_launcher, frame.data + done, frame.len - done);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            break;
        }
        done += (size_t)n;
    }
    free(frame.data);
}

static void spawn(uint32_t id, uint64_t fsize, const char *command) {
    struct buffer p = {0};
    for (int i = 0; i < 4; i++) {
        uint64_t limit = i == 2 ? fsize : 0;
        append_u32(&p, (uint32_t)(limit >> 32));
        append_u32(&p, (uint32_t)limit);
    }
    char cwd[4096];
    if (getcwd(cwd, sizeof(cwd)) == NULL) {
        exit(3);
    }
    append_str(&p, cwd);
    append_u32(&p, 3);
    append_str(&p, "/bin/sh");
    append_str(&p, "-c");
    append_str(&p, command);
    uint32_t envc = 0;
    while (environ[envc] != NULL) {
        envc++;
    }
    append_u32(&p, envc);
    for (uint32_t i = 0; i < envc; i++) {
        append_str(&p, environ[i]);
    }
    send_request('S', id, &p);
    free(p.data);
}

/* Prints the frames that arrive within timeout_ms (-1: no limit); stops early at wait_id's exit. */
static void pump(long timeout_ms, int waiting, uint32_t wait_id) {
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);
    while (!launcher_closed && !(waiting && wait_id < MAX_TRACKED_ID && exited[wait_id])) {
        int budget = -1;
        if (timeout_ms >= 0) {
            struct timespec now;
            clock_gettime(CLOCK_MONOTONIC, &now);
            long elapsed = (now.tv_sec - start.tv_sec) * 1000 + (now.tv_nsec - start.tv_nsec) / 1000000;
            if (elapsed >= timeout_ms) {
                return;
            }
            budget = (int)(timeout_ms - elapsed);
        }
        struct pollfd fd = {.fd = from_launcher, .events = POLLIN};
        int rc = poll(&fd, 1, budget);
        if (rc < 0 && errno == EINTR) {
            continue;
        }
        if (rc <= 0) {
            return;
        }
        if (in_len == in_capacity) {
            in_capacity = in_capacity == 0 ? 65536 : in_capacity * 2;
            in = realloc(in, in_capacity);
            if (in == NULL) {
                exit(3);
            }
        }
        ssize_t n = read(from_launcher, in + in_len, in_capacity - in_len);
        if (n <= 0) {
            launcher_closed = 1;
            return;
        }
        in_len += (size_t)n;
        size_t offset = 0;
        int done = 0;
        while (in_len - offset >= 4) {
            uint32_t len = get_u32(in + offset);
            if (len < 5 || in_len - offset - 4 < len) {
                break;
            }
            uint8_t type = in[offset + 4];
            uint32_t id = get_u32(in + offset + 5);
            const uint8_t *payload = in + offset + 9;
            uint32_t payload_len = len - 5;
            if (type == 'R') {
                printf("ready %u\n", get_u32(payload));
            } else if (type == 'O') {
                printf("out %u ", id);
                fwrite(payload, 1, payload_len, stdout);
                if (payload_len == 0 || payload[payload_len - 1] != '\n') {
                    putchar('\n');
                }
            } else if (type == 'X') {
                printf("exit %u %u\n", id, get_u32(payload));
                if (id < MAX_TRACKED_ID) {
                    exited[id] = 1;
                }
                if (waiting && id == wait_id) {
                    done = 1;
                }
            } else {
                printf("unknown frame %c\n", type);
            }
            fflush(stdout);
            offset += 4 + (size_t)len;
        }
        memmove(in, in + offset, in_len - offset);
        in_len -= offset;
        if (done) {
            return;
        }
    }
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: session-client LAUNCHER --session [launcher options] < script\n");
        return 64;
    }
    int requests[2], frames[2];
    if (pipe(requests) != 0 || pipe(frames) != 0) {
        return 3;
    }
    pid_t launcher = fork();
    if (launcher < 0) {
        return 3;
    }
    if (launcher == 0) {
        dup2(requests[0], STDIN_FILENO);
        dup2(frames[1], STDOUT_FILENO);
        close(requests[0]);
        close(requests[1]);
        close(frames[0]);
        close(frames[1]);
        execv(argv[1], &argv[1]);
        _exit(127);
    }
    close(requests[0]);
    close(frames[1]);
    to_launcher = requests[1];
    from_launcher = frames[0];

    char *line = NULL;
    size_t capacity = 0;
    while (getline(&line, &capacity, stdin) > 0) {
        line[strcspn(line, "\n")] = '\0';
        char *rest = NULL;
        if (strncmp(line, "spawn ", 6) == 0) {
            uint32_t id = (uint32_t)strtoul(line + 6, &rest, 10);
            spawn(id, 0, rest + 1);
        } else if (strncmp(line, "fsize ", 6) == 0) {
            uint32_t id = (uint32_t)strtoul(line + 6, &rest, 10);
            uint64_t bytes = strtoull(rest, &rest, 10);
            spawn(id, bytes, rest + 1);
        } else if (strncmp(line, "kill ", 5) == 0) {
            send_request('K', (uint32_t)strtoul(line + 5, NULL, 10), NULL);
        } else if (strncmp(line, "wait ", 5) == 0) {
            pump(-1, 1, (uint32_t)strtoul(line + 5, NULL, 10));
        } else if (strncmp(line, "sleep ", 6) == 0) {
            pump(strtol(line + 6, NULL, 10), 0, 0);
        } else if (line[0] != '\0' && line[0] != '#') {
            fprintf(stderr, "session-client: unknown line: %s\n", line);
            return 64;
        }
    }
    close(to_launcher);
    pump(-1, 0, 0);
    int status = 0;
    while (waitpid(launcher, &status, 0) < 0 && errno == EINTR) {
    }
    printf("closed %d\n", WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status));
    return 0;
}
