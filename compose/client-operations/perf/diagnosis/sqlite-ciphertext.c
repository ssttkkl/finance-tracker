#include <sqlite3ext.h>
SQLITE_EXTENSION_INIT1

typedef struct {
    sqlite3_blob *blob;
    sqlite3_int64 row;
} CiphertextReader;

static void close_reader(CiphertextReader *reader) {
    if (reader->blob) {
        sqlite3_blob_close(reader->blob);
        reader->blob = 0;
    }
}

static void destroy_reader(void *data) {
    CiphertextReader *reader = data;
    close_reader(reader);
    sqlite3_free(reader);
}

static void ciphertext_chunk(sqlite3_context *context, int argc, sqlite3_value **argv) {
    (void)argc;
    CiphertextReader *reader = sqlite3_user_data(context);
    sqlite3_int64 row = sqlite3_value_int64(argv[0]);
    int offset = sqlite3_value_int(argv[1]);
    int length = sqlite3_value_int(argv[2]);
    if (offset == 0 && length == 0) {
        close_reader(reader);
        return;
    }
    if (offset < 0 || length <= 0 || length > 256 * 1024) {
        sqlite3_result_error(context, "Invalid ciphertext chunk", -1);
        return;
    }
    sqlite3 *connection = sqlite3_context_db_handle(context);
    if (!reader->blob || reader->row != row) {
        close_reader(reader);
        int opened = sqlite3_blob_open(connection, "main", "client_state", "payload", row, 0, &reader->blob);
        if (opened != SQLITE_OK) {
            sqlite3_result_error_code(context, opened);
            return;
        }
        reader->row = row;
    }
    void *buffer = sqlite3_malloc(length);
    if (!buffer) {
        sqlite3_result_error_nomem(context);
        return;
    }
    int status = sqlite3_blob_read(reader->blob, buffer, length, offset);
    if (status != SQLITE_OK) {
        sqlite3_free(buffer);
        close_reader(reader);
        sqlite3_result_error_code(context, status);
        return;
    }
    sqlite3_result_blob(context, buffer, length, sqlite3_free);
}

int sqlite3_ftciphertext_init(sqlite3 *database, char **error, const sqlite3_api_routines *api) {
    (void)error;
    SQLITE_EXTENSION_INIT2(api);
    CiphertextReader *reader = sqlite3_malloc(sizeof *reader);
    if (!reader) return SQLITE_NOMEM;
    *reader = (CiphertextReader){0};
    return sqlite3_create_function_v2(database, "ft_ciphertext_chunk", 3, SQLITE_UTF8 | SQLITE_DIRECTONLY,
        reader, ciphertext_chunk, 0, 0, destroy_reader);
}
