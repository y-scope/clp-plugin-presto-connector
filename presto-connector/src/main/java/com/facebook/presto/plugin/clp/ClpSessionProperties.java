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
package com.facebook.presto.plugin.clp;

import static com.facebook.presto.common.type.VarcharType.VARCHAR;
import static java.util.Locale.ENGLISH;

import java.util.List;

import com.facebook.presto.spi.session.PropertyMetadata;
import com.google.common.collect.ImmutableList;

public final class ClpSessionProperties {
    public static final String TIMESTAMP_ARCHIVE_SELECTION_MODE
            = "timestamp_archive_selection_mode";
    public static final String INCLUDE_ARCHIVES_WITHOUT_TIMESTAMPS
            = "include_archives_without_timestamps";

    private ClpSessionProperties() {}

    public static List<PropertyMetadata<?>> getSessionProperties() {
        return ImmutableList.of(
                new PropertyMetadata<>(
                        TIMESTAMP_ARCHIVE_SELECTION_MODE,
                        "Archive selection mode for timestamp filters: FAST or EXACT",
                        VARCHAR,
                        ClpTimestampArchiveSelectionMode.class,
                        ClpTimestampArchiveSelectionMode.FAST,
                        false,
                        value -> parseMode((String)value),
                        ClpTimestampArchiveSelectionMode::name
                ),
                PropertyMetadata.booleanProperty(
                        INCLUDE_ARCHIVES_WITHOUT_TIMESTAMPS,
                        "Whether timestamp filters include archives without timestamp metadata "
                                + "([0, 0])",
                        false,
                        false
                )
        );
    }

    private static ClpTimestampArchiveSelectionMode parseMode(String value) {
        try {
            return ClpTimestampArchiveSelectionMode.valueOf(value.trim().toUpperCase(ENGLISH));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid " + TIMESTAMP_ARCHIVE_SELECTION_MODE + ": " + value
                            + ". Expected FAST or EXACT.",
                    e
            );
        }
    }
}
