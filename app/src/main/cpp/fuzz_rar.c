// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#include <stdint.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

#include "archive.h"
#include "archive_entry.h"

static int next(struct archive *archive, struct archive_entry **entry) {
    int status = archive_read_next_header(archive, entry);
    return status != ARCHIVE_EOF && status >= ARCHIVE_WARN;
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    static char path[32], page[1 << 16];
    static int file = -1;
    if (file < 0) {
        file = memfd_create("comic", 0);
        snprintf(path, sizeof path, "/proc/self/fd/%d", file);
    }
    if (ftruncate(file, 0) || pwrite(file, data, size, 0) != (ssize_t)size) return -1;

    struct archive *archive = archive_read_new();
    archive_read_support_format_rar(archive);
    archive_read_support_format_rar5(archive);
    if (archive_read_open_filename(archive, path, sizeof page) == ARCHIVE_OK) {
        struct archive_entry *entry;
        while (next(archive, &entry)) {
            archive_entry_pathname_utf8(entry);
            while (archive_read_data(archive, page, sizeof page) > 0) continue;
        }
    }
    archive_read_free(archive);
    return 0;
}
