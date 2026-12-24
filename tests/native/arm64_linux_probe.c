/*
 * Safe, standalone ARM64 Linux user-space smoke test (not an Android/Bionic JNI test).
 * Compile with aarch64-linux-gnu-gcc -static -pthread and execute via qemu-aarch64-static.
 */
#define _GNU_SOURCE
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>

static _Thread_local int thread_local_value = 41;
static volatile sig_atomic_t received_signal = 0;

static void on_usr1(int signum) {
  if (signum == SIGUSR1) received_signal = 1;
}

static void *worker(void *ignored) {
  (void)ignored;
  if (thread_local_value != 41) return (void *)(intptr_t)1;
  thread_local_value = 42;
  return (void *)(intptr_t)(thread_local_value == 42 ? 0 : 2);
}

int main(void) {
  struct sigaction handler;
  memset(&handler, 0, sizeof(handler));
  handler.sa_handler = on_usr1;
  sigemptyset(&handler.sa_mask);
  if (sigaction(SIGUSR1, &handler, NULL) != 0 || raise(SIGUSR1) != 0 || !received_signal) {
    fputs("ARM64 Linux signal handling failed\n", stderr);
    return 10;
  }

  void *memory = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (memory == MAP_FAILED) {
    fputs("ARM64 Linux mmap failed\n", stderr);
    return 11;
  }
  memset(memory, 0x5a, 4096);
  if (((unsigned char *)memory)[4095] != 0x5a || munmap(memory, 4096) != 0) {
    fputs("ARM64 Linux memory mapping failed\n", stderr);
    return 12;
  }

  pthread_t thread;
  thread_local_value = 43;
  if (pthread_create(&thread, NULL, worker, NULL) != 0) {
    fputs("ARM64 Linux pthread_create failed\n", stderr);
    return 13;
  }
  void *outcome = NULL;
  if (pthread_join(thread, &outcome) != 0 || outcome != NULL || thread_local_value != 43) {
    fputs("ARM64 Linux thread-local storage failed\n", stderr);
    return 14;
  }

  puts("{\"arm64_linux_elf\":true,\"pthread\":true,\"tls\":true,\"signal\":true,\"mmap\":true}");
  return 0;
}
