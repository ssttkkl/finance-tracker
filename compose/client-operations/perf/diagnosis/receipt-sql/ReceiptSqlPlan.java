import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;

class ReceiptSqlPlan {
    private static final int PAGE_ROW_LIMIT = 8192;
    private static final String EXPLAIN = "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) ";

    public static void main(String[] args) throws Exception {
        Path repository = Path.of(args[0]);
        Path windows = Path.of(args[1]);
        Path evidence = Path.of(args[2]);
        String workspace = args[3];
        String key = args[4];
        URI postgres = URI.create(System.getenv("PAGE_TEST_URL"));
        if (!postgres.getPath().endsWith("_test")) throw new IllegalArgumentException("Expected test database");
        String[] login = postgres.getUserInfo().split(":", 2);
        var properties = new Properties();
        properties.setProperty("user", login[0]);
        properties.setProperty("password", login[1]);
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "30");

        String source = Files.readString(repository);
        String metadataSql = template(source, "private fun postgresImportPage(", "val query = \"\"\"");
        String headerProjection = template(source, "private fun postgresImportPage(", "val projection = if (header) \"\"\"");
        String itemsSql = template(source, "private fun postgresImportPageItems(", "val query = \"\"\"");

        try (var connection = DriverManager.getConnection("jdbc:postgresql://" + postgres.getHost() + ":" +
                                                          postgres.getPort() + postgres.getRawPath(), properties)) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            String user = receiptUser(connection, workspace, key);
            try (var counts = Files.newBufferedWriter(evidence.resolve("jdbc-text.tsv"))) {
                counts.write("page\tsection\toffset\tstored_section_items\tmetadata_rows\theader_json_bytes\t"
                             + "jdbc_item_rows\tjdbc_item_json_bytes\tmax_item_json_bytes\n");
                for (String line : Files.readAllLines(windows)) {
                    String[] fields = line.split("\t", -1);
                    String page = fields[0];
                    String section = fields[1];
                    int offset = Integer.parseInt(fields[2]);
                    int expectedRows = Integer.parseInt(fields[3]);
                    long totalRows = Long.parseLong(fields[4]);
                    String label = page + "-" + section;
                    boolean header = section.equals("header");
                    boolean pending = section.equals("pending_transaction_ids");
                    String projection = header ? headerProjection
                        : "coalesce(json_array_length(" + (pending ? "pending" : "write_set -> ?") + "), 0) as item_count";
                    String metadata = metadataSql.replace("$projection", projection);
                    try (var statement = connection.prepareStatement(EXPLAIN + metadata)) {
                        bindMetadata(statement, workspace, user, key, section, header, pending);
                        savePlan(statement, evidence.resolve(label + "-metadata.json"), workspace, user, key);
                    }
                    long headerBytes = 0;
                    try (var statement = connection.prepareStatement(metadata)) {
                        bindMetadata(statement, workspace, user, key, section, header, pending);
                        try (var result = statement.executeQuery()) {
                            if (!result.next() || result.getLong("item_count") != totalRows)
                                throw new IllegalStateException("Metadata disagrees with HTTP: " + label);
                            if (header) headerBytes = utf8(result.getString("header"));
                            if (result.next()) throw new IllegalStateException("More than one receipt");
                        }
                    }

                    long bytes = 0;
                    int largest = 0;
                    int rows = 0;
                    if (!header && totalRows > offset) {
                        String array = pending ? "result_summary -> 'pending_transaction_ids'" : "result_summary -> 'write_set_result' -> ?";
                        String items = itemsSql.replace("$array", array);
                        try (var statement = connection.prepareStatement(EXPLAIN + items)) {
                            bindItems(statement, workspace, user, key, section, offset, pending);
                            savePlan(statement, evidence.resolve(label + "-items.json"), workspace, user, key);
                        }
                        try (var statement = connection.prepareStatement(items)) {
                            bindItems(statement, workspace, user, key, section, offset, pending);
                            try (var result = statement.executeQuery()) {
                                while (result.next()) {
                                    int length = utf8(result.getString(1));
                                    bytes += length;
                                    largest = Math.max(largest, length);
                                    rows++;
                                }
                            }
                        }
                    }
                    if ((!header && rows != expectedRows) || (header && expectedRows != 1))
                        throw new IllegalStateException("JDBC query and unchanged HTTP window differ: " + label);
                    counts.write(String.join("\t", page, section, "" + offset, "" + totalRows, "1", "" + headerBytes,
                        "" + rows, "" + bytes, "" + largest) + "\n");
                }
            }
            try (var statement = connection.prepareStatement(
                "SELECT octet_length(result_summary::text) AS stored_bytes FROM cash_mutation_receipts " +
                "WHERE workspace_id = ? AND user_id = ? AND idempotency_key = ? AND operation_kind = 'cash_write_set'")) {
                bindIdentity(statement, 1, workspace, user, key);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new IllegalStateException("Missing receipt");
                    Files.writeString(evidence.resolve("stored-result-summary-bytes.txt"), rows.getString(1) + "\n");
                }
            }
            try (var statement = connection.prepareStatement("""
                SELECT (SELECT count(*) FROM cash_transactions WHERE workspace_id=? AND deleted_at IS NULL) AS rows,
                       (SELECT sum(amount) FROM cash_transactions
                        WHERE workspace_id=? AND deleted_at IS NULL AND currency='CNY') AS total,
                       (SELECT count(*) FROM cash_source_bindings WHERE workspace_id=?) AS bindings,
                       (SELECT ledger_seq FROM workspaces WHERE id=?) AS version
                """)) {
                for (int index = 1; index <= 4; index++) statement.setString(index, workspace);
                try (var row = statement.executeQuery()) {
                    if (!row.next() || row.getInt("rows") != 3000 || row.getInt("bindings") != 9000 ||
                        row.getBigDecimal("total").compareTo(new java.math.BigDecimal("-37200.00")) != 0 ||
                        row.getLong("version") != 2) throw new IllegalStateException("Seeded receipt ledger disagrees");
                    Files.writeString(evidence.resolve("receipt-facts.txt"), "3000 CNY posted rows, total -37200.00, 9000 bindings, ledger version 2\n");
                }
            }
            connection.rollback();
        }
    }

    private static String template(String source, String method, String field) {
        int methodStart = source.indexOf(method);
        int open = source.indexOf(field, methodStart);
        int start = open + field.length();
        int end = source.indexOf("\"\"\"", start);
        if (methodStart < 0 || open < 0 || end < 0) throw new IllegalStateException("SQL template missing");
        return source.substring(start, end);
    }

    private static String receiptUser(Connection connection, String workspace, String key) throws Exception {
        try (var query = connection.prepareStatement(
            "SELECT user_id FROM cash_mutation_receipts WHERE workspace_id=? AND idempotency_key=? AND operation_kind='cash_write_set'")) {
            query.setString(1, workspace);
            query.setString(2, key);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("No committed original receipt");
                String user = rows.getString(1);
                if (rows.next()) throw new IllegalStateException("Key is ambiguous");
                return user;
            }
        }
    }

    private static int bindIdentity(PreparedStatement query, int position, String workspace, String user, String key) throws Exception {
        query.setString(position++, workspace);
        query.setString(position++, user);
        query.setString(position++, key);
        return position;
    }

    private static void bindMetadata(PreparedStatement query, String workspace, String user, String key,
                                     String section, boolean header, boolean pending) throws Exception {
        int position = bindIdentity(query, 1, workspace, user, key);
        if (!header && !pending) query.setString(position, section);
    }

    private static void bindItems(PreparedStatement query, String workspace, String user, String key,
                                  String section, int offset, boolean pending) throws Exception {
        int position = 1;
        if (!pending) query.setString(position++, section);
        position = bindIdentity(query, position, workspace, user, key);
        query.setInt(position++, offset);
        query.setInt(position, PAGE_ROW_LIMIT);
        query.setFetchSize(8);
    }

    private static void savePlan(PreparedStatement statement, Path report, String... identifiers) throws Exception {
        try (ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new IllegalStateException("EXPLAIN returned no plan");
            String plan = result.getString(1);
            for (String identifier : identifiers) plan = plan.replace(identifier, "[synthetic-id]");
            Files.writeString(report, plan + "\n");
        }
    }

    private static int utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
