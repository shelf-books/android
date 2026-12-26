// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#include "archive.h"
#include "archive_entry.h"
#include "fuzz.h"

static int next(struct archive *archive, struct archive_entry **entry) {
    int status = archive_read_next_header(archive, entry);
    return status != ARCHIVE_EOF && status >= ARCHIVE_WARN;
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    static char page[1 << 16];
    const char *path = input_file(data, size);
    if (!path) return -1;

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
