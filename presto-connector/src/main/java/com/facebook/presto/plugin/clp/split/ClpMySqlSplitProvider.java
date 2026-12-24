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
import java.sql.Statement;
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
import com.facebook.presto.plugin.clp.ClpTimestampArchiveSelectionMode;

public class ClpMySqlSplitProvider implements ClpSplitProvider {
    private static final String SQL_SELECT_ELIGIBLE_TIMESTAMP_FIELDS
            = "SELECT c.name FROM `%1$scolumn_metadata` c"
                    + " JOIN `%1$sdatasets` d ON c.dataset_id = d.id"
                    + " WHERE d.name = ? AND d.is_deleted = FALSE"
                    + " AND c.name IN (%2$s) GROUP BY c.name"
                    + " HAVING MIN(c.type) = %3$d AND MAX(c.type) = %3$d";

    private static final String SQL_SELECT_ARCHIVES_TEMPLATE = "SELECT a.uuid FROM `%1$sarchives` a"
            + " JOIN `%1$sdatasets` d ON a.dataset_id = d.id"
            + " WHERE d.name = ? AND d.is_deleted = FALSE";

    private static final String SQL_SELECT_LONG_SPAN_ARCHIVES_TEMPLATE
            = "SELECT a.uuid FROM `%1$slong_span_archives` a"
                    + " JOIN `%1$sdatasets` d ON a.dataset_id = d.id"
                    + " WHERE d.name = ? AND d.is_deleted = FALSE";

    private static final Logger log = Logger.get(ClpMySqlSplitProvider.class);

    private final ClpConfig config;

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
        return listSplits(clpTableLayoutHandle, ClpTimestampArchiveSelectionMode.FAST, false);
    }

    @Override
    public List<ClpSplit> listSplits(
            ClpTableLayoutHandle clpTableLayoutHandle,
            ClpTimestampArchiveSelectionMode mode
    ) {
        return listSplits(clpTableLayoutHandle, mode, false);
    }

    @Override
    public List<ClpSplit> listSplits(
            ClpTableLayoutHandle clpTableLayoutHandle,
            ClpTimestampArchiveSelectionMode mode,
            boolean includeArchivesWithoutTimestamps
    ) {
        ImmutableList.Builder<ClpSplit> splits = new ImmutableList.Builder<>();
        ClpTableHandle clpTableHandle = clpTableLayoutHandle.getTable();
        String tablePath = clpTableHandle.getTablePath();
        String tableName = clpTableHandle.getSchemaTableName().getTableName();
        String prefix = config.getMetadataTablePrefix();
        String archivePathQuery = format(SQL_SELECT_ARCHIVES_TEMPLATE, prefix);
        String longSpanArchivePathQuery = format(SQL_SELECT_LONG_SPAN_ARCHIVES_TEMPLATE, prefix);
        try (Connection connection = getConnection()) {
            selectDatabase(connection);
            Map<String, Range> timestampRanges = clpTableLayoutHandle.getTimestampRanges();
            if (timestampRanges.isEmpty()) {
                addSplits(
                        connection,
                        archivePathQuery,
                        clpTableLayoutHandle,
                        tableName,
                        tablePath,
                        splits
                );
            } else {
                // A new archive could change which timestamp fields are eligible between reads.
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                connection.setAutoCommit(false);
                TimestampBounds bounds = getTimestampBounds(connection, tableName, timestampRanges);
                if (!bounds.hasOverlaps()) {
                    String query = archivePathQuery;
                    if (!includeArchivesWithoutTimestamps) {
                        query += excludeNoTimestampArchivesFilter();
                    }
                    addSplits(
                            connection,
                            query,
                            clpTableLayoutHandle,
                            tableName,
                            tablePath,
                            splits
                    );
                } else {
                    addTimestampFilteredSplits(
                            connection,
                            archivePathQuery,
                            longSpanArchivePathQuery,
                            bounds,
                            mode,
                            includeArchivesWithoutTimestamps,
                            clpTableLayoutHandle,
                            tableName,
                            tablePath,
                            splits
                    );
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

    private void addTimestampFilteredSplits(
            Connection connection,
            String archivePathQuery,
            String longSpanArchivePathQuery,
            TimestampBounds bounds,
            ClpTimestampArchiveSelectionMode mode,
            boolean includeArchivesWithoutTimestamps,
            ClpTableLayoutHandle clpTableLayoutHandle,
            String tableName,
            String tablePath,
            ImmutableList.Builder<ClpSplit> splits
    )
            throws SQLException {
        long thresholdMs = config.getLongSpanArchiveThresholdMs();
        if (ClpTimestampArchiveSelectionMode.EXACT == mode) {
            // CLP stores archives spanning more than 24 hours in long_span_archives, so EXACT
            // must look back at least 24 hours to include them.
            thresholdMs = Math.max(thresholdMs, ClpConfig.DEFAULT_LONG_SPAN_ARCHIVE_THRESHOLD_MS);
        }
        Long cutoff = computeLowerBoundCutoff(bounds.effectiveLow, thresholdMs);
        if (null == cutoff) {
            String query;
            if (includeArchivesWithoutTimestamps) {
                query = archivePathQuery + format(
                        " AND ((%s) OR (a.begin_timestamp_millisecs = 0 AND a.end_timestamp_millisecs = 0))",
                        bounds.overlaps
                );
            } else {
                query = archivePathQuery + format(" AND (%s)", bounds.overlaps)
                        + excludeNoTimestampArchivesFilter();
            }
            addSplits(connection, query, clpTableLayoutHandle, tableName, tablePath, splits);
            return;
        }

        String rangeQuery = archivePathQuery + format(
                " AND (%s) AND a.begin_timestamp_millisecs >= %d",
                bounds.overlaps,
                cutoff
        );
        if (cutoff <= 0 || !includeArchivesWithoutTimestamps) {
            rangeQuery += excludeNoTimestampArchivesFilter();
        }
        addSplits(connection, rangeQuery, clpTableLayoutHandle, tableName, tablePath, splits);

        if (ClpTimestampArchiveSelectionMode.EXACT == mode) {
            // The first query uses begin >= cutoff and this query uses begin < cutoff.
            String longSpanQuery = longSpanArchivePathQuery + format(
                    " AND (%s) AND a.begin_timestamp_millisecs < %d",
                    bounds.overlaps,
                    cutoff
            );
            addSplits(
                    connection,
                    longSpanQuery,
                    clpTableLayoutHandle,
                    tableName,
                    tablePath,
                    splits
            );
        }

        if (includeArchivesWithoutTimestamps) {
            String noTimestampQuery = archivePathQuery
                    + " AND a.begin_timestamp_millisecs = 0 AND a.end_timestamp_millisecs = 0";
            addSplits(
                    connection,
                    noTimestampQuery,
                    clpTableLayoutHandle,
                    tableName,
                    tablePath,
                    splits
            );
        }
    }

    private static String excludeNoTimestampArchivesFilter() {
        return " AND NOT (" + "a.begin_timestamp_millisecs = 0 AND a.end_timestamp_millisecs = 0)";
    }

    private static Long computeLowerBoundCutoff(Long effectiveLow, long longSpanThresholdMs) {
        if (null == effectiveLow || effectiveLow < Long.MIN_VALUE + longSpanThresholdMs) {
            return null;
        }
        long cutoff = effectiveLow - longSpanThresholdMs;
        return Long.MIN_VALUE == cutoff ? null : cutoff;
    }

    private static void addSplits(
            Connection connection,
            String query,
            ClpTableLayoutHandle clpTableLayoutHandle,
            String tableName,
            String tablePath,
            ImmutableList.Builder<ClpSplit> splits
    )
            throws SQLException {
        log.debug("Query for archive: %s", query);
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, tableName);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    String archiveId = readArchiveUuid(resultSet);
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
    private TimestampBounds getTimestampBounds(
            Connection connection,
            String tableName,
            Map<String, Range> timestampRanges
    ) {
        String prefix = config.getMetadataTablePrefix();
        String paths = String.join(", ", nCopies(timestampRanges.size(), "?"));
        String eligibleTimestampFieldsQuery = format(
                SQL_SELECT_ELIGIBLE_TIMESTAMP_FIELDS,
                prefix,
                paths,
                Timestamp.getType()
        );
        StringJoiner overlaps = new StringJoiner(" AND ");
        Long effectiveLow = null;
        try (
                PreparedStatement statement = connection.prepareStatement(
                        eligibleTimestampFieldsQuery
                )
        ) {
            int parameterIndex = 1;
            statement.setString(parameterIndex++, tableName);
            for (String path : timestampRanges.keySet()) {
                statement.setBytes(parameterIndex++, path.getBytes(UTF_8));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    String path = new String(resultSet.getBytes(1), UTF_8);
                    Range range = timestampRanges.get(path);
                    if (null == range) {
                        continue;
                    }
                    if (!range.isLowUnbounded()) {
                        long lowBound = (long)range.getLowBoundedValue();
                        overlaps.add(
                                format(
                                        "a.end_timestamp_millisecs %s %d",
                                        range.isLowInclusive() ? ">=" : ">",
                                        lowBound
                                )
                        );
                        if (null == effectiveLow || lowBound > effectiveLow) {
                            effectiveLow = lowBound;
                        }
                    }
                    if (!range.isHighUnbounded()) {
                        overlaps.add(
                                format(
                                        "a.begin_timestamp_millisecs %s %d",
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
            return TimestampBounds.NONE;
        }
        if (0 == overlaps.length()) { return TimestampBounds.NONE; }
        return new TimestampBounds(overlaps.toString(), effectiveLow);
    }

    private Connection getConnection() throws SQLException {
        return DriverManager.getConnection(
                config.getMetadataDbUrl(),
                config.getMetadataDbUser(),
                config.getMetadataDbPassword()
        );
    }

    private void selectDatabase(Connection connection) throws SQLException {
        String dbName = config.getMetadataDbName();
        if (dbName != null && !dbName.isEmpty()) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(format("USE `%s`", dbName));
            }
        }
    }

    private static final class TimestampBounds {
        private static final TimestampBounds NONE = new TimestampBounds("", null);

        private final String overlaps;
        private final Long effectiveLow;

        private TimestampBounds(String overlaps, Long effectiveLow) {
            this.overlaps = overlaps;
            this.effectiveLow = effectiveLow;
        }

        private boolean hasOverlaps() {
            return !overlaps.isEmpty();
        }
    }
}
