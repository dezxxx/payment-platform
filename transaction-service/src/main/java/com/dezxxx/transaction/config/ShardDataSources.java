package com.dezxxx.transaction.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.apache.shardingsphere.driver.jdbc.core.connection.ShardingSphereConnection;
import org.springframework.stereotype.Component;

// the pools ShardingSphere opens to each shard, by its name (ds_0, ds_1): for work that must reach one shard
// even when the other is down
@Component
@RequiredArgsConstructor
public class ShardDataSources {

    private final DataSource dataSource;

    public Map<String, DataSource> byName() {
        try (Connection connection = dataSource.getConnection()) {
            ShardingSphereConnection sharding = connection.unwrap(ShardingSphereConnection.class);
            Map<String, DataSource> shards = new LinkedHashMap<>();
            sharding.getContextManager().getStorageUnits(sharding.getCurrentDatabaseName())
                    .forEach((name, unit) -> shards.put(name, unit.getDataSource()));
            return shards;
        } catch (SQLException ex) {
            throw new IllegalStateException("Cannot read the shard pools from ShardingSphere", ex);
        }
    }
}
