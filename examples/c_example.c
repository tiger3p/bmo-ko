/* Minimal C example using include/bmo.h and POSIX mmap. */
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include "bmo.h"

static const uint8_t *map_readonly(const char *path, size_t *out_len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        return NULL;
    }
    void *ptr = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (ptr == MAP_FAILED) return NULL;
    *out_len = (size_t)st.st_size;
    return (const uint8_t *)ptr;
}

int main(int argc, char **argv) {
    const char *lex_path = (argc > 1) ? argv[1] : "models/bmo_lex.bin";
    const char *mod_path = (argc > 2) ? argv[2] : "models/bmo_model.bin";
    const char *text = (argc > 3) ? argv[3] : "하늘을 나는 새가 보인다";

    size_t lex_len = 0, mod_len = 0;
    const uint8_t *lex_ptr = map_readonly(lex_path, &lex_len);
    const uint8_t *mod_ptr = map_readonly(mod_path, &mod_len);
    if (!lex_ptr || !mod_ptr) {
        fprintf(stderr, "Failed to mmap %s or %s\n", lex_path, mod_path);
        return 1;
    }

    bmo_analyzer_t *az = NULL;
    bmo_workspace_t *ws = NULL;
    if (bmo_analyzer_open_bytes(lex_ptr, lex_len, mod_ptr, mod_len, &az) != BMO_OK ||
        bmo_workspace_create(&ws) != BMO_OK) {
        fprintf(stderr, "Failed to initialize BMO analyzer\n");
        return 1;
    }

    bmo_options_t opt = bmo_options_default();
    opt.decompound_mode = BMO_DECOMPOUND_MIXED;

    const bmo_token_t *toks = NULL;
    size_t count = 0;
    if (bmo_analyze(az, ws, text, strlen(text), &opt, &toks, &count) == BMO_OK) {
        for (size_t i = 0; i < count; ++i) {
            const char *pos = bmo_pos_name(toks[i].pos, NULL);
            printf("%.*s/%s [%u..%u] (inc=%u, len=%u)\n",
                   (int)toks[i].form_len, toks[i].form_ptr, pos ? pos : "UNK",
                   toks[i].byte_start, toks[i].byte_end,
                   toks[i].position_increment, toks[i].position_length);
        }
    }

    bmo_workspace_destroy(ws);
    bmo_analyzer_destroy(az);
    munmap((void *)mod_ptr, mod_len);
    munmap((void *)lex_ptr, lex_len);
    return 0;
}
