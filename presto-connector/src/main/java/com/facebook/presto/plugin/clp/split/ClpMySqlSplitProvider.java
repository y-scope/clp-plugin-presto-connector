/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.facebook.presto.plugin.clp.split;

import static com.facebook.presto.plugin.clp.ClpErrorCode.CLP_UNSUPPORTED_SPLIT_SOURCE;
import static com.facebook.presto.plugin.clp.ClpSplit.SplitType.ARCHIVE;
import static com.facebook.presto.plugin.clp.metadata.ClpMySqlMetadataProvider.COLUMN_METADATA_TABLE_SUFFIX;
import static com.facebook.presto.plugin.clp.metadata.ClpSchemaTreeNodeType.Timestamp;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.nCopies;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import javax.inject.Inject;

import com.facebook.airlift.log.Logger;
import com.facebook.presto.common.predicate.Range;
import com.facebook.presto.spi.PrestoException;
import com.google.common.collect.ImmutableList;

import com.facebook.presto.plugin.clp.ClpConfig;
import com.facebook.presto.plugin.clp.ClpSplit;
import com.facebook.presto.plugin.clp.ClpTableHandle;
import com.facebook.presto.plugin.clp.ClpTableLayoutHandle;
import com.facebook.presto.plugin.clp.metadata.ClpMySqlSchema;

public class ClpMySqlSplitProvider implements ClpSplitProvider {
    // Column names
    public static final String ARCHIVES_TABLE_COLUMN_ID = "id";
    public static final String ARCHIVES_TABLE_COLUMN_BEGIN_TIMESTAMP = "begin_timestamp";
    public static final String ARCHIVES_TABLE_COLUMN_END_TIMESTAMP = "end_timestamp";

    // Table suffixes
    public static final String ARCHIVES_TABLE_SUFFIX = "_archives";

    // SQL templates
    private static final String SQL_SELECT_ARCHIVES_TEMPLATE = format(
            "SELECT `%s` FROM `%%s%%s%s`",
            ARCHIVES_TABLE_COLUMN_ID,
            ARCHIVES_TABLE_SUFFIX
    );

    // A path can have different types in different datasets. Group only the requested dataset's
    // rows.
    private static final String SQL_ELIGIBLE_TIMESTAMP_FIELDS = "c.name IN (%s) GROUP BY c.name"
            + " HAVING MIN(c.type) = %d AND MAX(c.type) = %d";
    private static final String SQL_SELECT_SHARED_FIELDS
            = "SELECT c.name FROM `%scolumn_metadata` c"
                    + " JOIN `%sdatasets` d ON c.dataset_id = d.id"
                    + " WHERE d.name = ? AND d.is_deleted = FALSE AND "
                    + SQL_ELIGIBLE_TIMESTAMP_FIELDS;
    private static final String SQL_SELECT_LEGACY_FIELDS = "SELECT c.name FROM `%s%s"
            + COLUMN_METADATA_TABLE_SUFFIX + "` c WHERE " + SQL_ELIGIBLE_TIMESTAMP_FIELDS;

    private static final String SQL_SELECT_SHARED_ARCHIVES_TEMPLATE
            = "SELECT a.uuid FROM `%1$sarchives` a"
                    + " JOIN `%1$sdatasets` d ON a.dataset_id = d.id"
                    + " WHERE d.name = ? AND d.is_deleted = FALSE";

    private static final Logger log = Logger.get(ClpMySqlSplitProvider.class);

    private final ClpConfig config;
    private final ClpMySqlSchema schema = new ClpMySqlSchema();

    @Inject
    public ClpMySqlSplitProvider(ClpConfig config) {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            log.error(e, "Failed to load MySQL JDBC driver");
            throw new RuntimeException("MySQL JDBC driver not found", e);
        }
        this.config = config;
    }

    @Override
    public List<ClpSplit> listSplits(ClpTableLayoutHandle clpTableLayoutHandle) {
        ImmutableList.Builder<ClpSplit> splits = new ImmutableList.Builder<>();
        ClpTableHandle clpTableHandle = clpTableLayoutHandle.getTable();
        String tablePath = clpTableHandle.getTablePath();
        String tableName = clpTableHandle.getSchemaTableName().getTableName();
        String prefix = config.getMetadataTablePrefix();
        try (Connection connection = getConnection()) {
            boolean shared = schema.usesSharedTables(connection, prefix);
            String archivePathQuery = shared ? format(SQL_SELECT_SHARED_ARCHIVES_TEMPLATE, prefix)
                    : format(SQL_SELECT_ARCHIVES_TEMPLATE, prefix, tableName);
            Map<String, Range> timestampRanges = clpTableLayoutHandle.getTimestampRanges();
            if (!timestampRanges.isEmpty()) {
                // A new archive could change which timestamp fields are eligible between reads.
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                connection.setAutoCommit(false);
                archivePathQuery += getTimestampBoundsFilter(
                        connection,
                        tableName,
                        timestampRanges,
                        shared
                );
            }
            log.debug("Query for archive: %s", archivePathQuery);
            try (PreparedStatement statement = connection.prepareStatement(archivePathQuery)) {
                if (shared) {
                    statement.setString(1, tableName);
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        String archiveId = shared ? readArchiveUuid(resultSet)
                                : resultSet.getString(ARCHIVES_TABLE_COLUMN_ID);
                        splits.add(
                                new ClpSplit(
                                        tablePath + "/" + archiveId,
                                        ARCHIVE,
                                        clpTableLayoutHandle.getKqlQuery()
                                )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            throw new PrestoException(
                    CLP_UNSUPPORTED_SPLIT_SOURCE,
                    "Failed to list archives for dataset " + tableName,
                    e
            );
        }

        ImmutableList<ClpSplit> result = splits.build();
        log.debug("Number of splits: %s", result.size());
        return result;
    }

    // Shared tables use a numeric row ID, but the filename is still the UUID in text form.
    private static String readArchiveUuid(ResultSet resultSet) throws SQLException {
        ByteBuffer bytes = ByteBuffer.wrap(resultSet.getBytes("uuid"));
        return new UUID(bytes.getLong(), bytes.getLong()).toString();
    }

    /**
     * A field is eligible for archive filtering if every archive containing it used it as the
     * timestamp key. Otherwise, its values may fall outside the archive bounds. An archive
     * missing the field can only cause an extra scan because the worker checks the field in KQL.
     */
    private String getTimestampBoundsFilter(
            Connection connection,
            String tableName,
            Map<String, Range> timestampRanges,
            boolean shared
    ) {
        String prefix = config.getMetadataTablePrefix();
        String paths = String.join(", ", nCopies(timestampRanges.size(), "?"));
        byte type = Timestamp.getType();
        String eligibleTimestampFieldsQuery = shared ? format(
                SQL_SELECT_SHARED_FIELDS,
                prefix,
                prefix,
                paths,
                type,
                type
        ) : format(SQL_SELECT_LEGACY_FIELDS, prefix, tableName, paths, type, type);
        String begin = shared ? "a.begin_timestamp_millisecs"
                : ARCHIVES_TABLE_COLUMN_BEGIN_TIMESTAMP;
        String end = shared ? "a.end_timestamp_millisecs" : ARCHIVES_TABLE_COLUMN_END_TIMESTAMP;
        StringJoiner overlaps = new StringJoiner(" AND ");
        try (
                PreparedStatement statement = connection.prepareStatement(
                        eligibleTimestampFieldsQuery
                )
        ) {
            int parameterIndex = 1;
            if (shared) {
                statement.setString(parameterIndex++, tableName);
            }
            for (String path : timestampRanges.keySet()) {
                if (shared) {
                    statement.setBytes(parameterIndex++, path.getBytes(UTF_8));
                } else {
                    statement.setString(parameterIndex++, path);
                }
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    String path = shared ? new String(resultSet.getBytes(1), UTF_8)
                            : resultSet.getString(1);
                    Range range = timestampRanges.get(path);
                    if (null == range) {
                        continue;
                    }
                    if (!range.isLowUnbounded()) {
                        overlaps.add(
                                format(
                                        "%s %s %d",
                                        end,
                                        range.isLowInclusive() ? ">=" : ">",
                                        (long)range.getLowBoundedValue()
                                )
                        );
                    }
                    if (!range.isHighUnbounded()) {
                        overlaps.add(
                                format(
                                        "%s %s %d",
                                        begin,
                                        range.isHighInclusive() ? "<=" : "<",
                                        (long)range.getHighBoundedValue()
                                )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            log.warn(
                    "Listing all archives of %s; cannot determine eligible timestamp fields: %s",
                    tableName,
                    e
            );
            return "";
        }
        if (0 == overlaps.length()) { return ""; }

        // Keep [0, 0] archives without a timestamp key, but only within the requested dataset.
        return format(
                " %s ((%s) OR (%s = 0 AND %s = 0))",
                shared ? "AND" : "WHERE",
                overlaps,
                begin,
                end
        );
    }

    private Connection getConnection() throws SQLException {
        Connection connection = DriverManager.getConnection(
                config.getMetadataDbUrl(),
                config.getMetadataDbUser(),
                config.getMetadataDbPassword()
        );
        String dbName = config.getMetadataDbName();
        if (dbName != null && !dbName.isEmpty()) {
            connection.createStatement().execute(format("USE `%s`", dbName));
        }
        return connection;
    }
}
