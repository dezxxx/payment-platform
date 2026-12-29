package com.dezxxx.transaction.metrics;

import com.dezxxx.transaction.config.ShardDataSources;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.jdbc.DataSourceUnwrapper;
import org.springframework.boot.jdbc.metadata.DataSourcePoolMetadataProvider;
import org.springframework.boot.jdbc.metadata.HikariDataSourcePoolMetadata;
import org.springframework.boot.jdbc.metrics.DataSourcePoolMetrics;
import org.springframework.stereotype.Component;

// Spring sees only the pool in front of ShardingSphere, not the pools of the shards
@Component
@RequiredArgsConstructor
public class ShardPoolMetrics implements MeterBinder {

    private static final DataSourcePoolMetadataProvider HIKARI = dataSource -> {
        HikariDataSource hikari = DataSourceUnwrapper.unwrap(dataSource, HikariConfigMXBean.class, HikariDataSource.class);
        return hikari == null ? null : new HikariDataSourcePoolMetadata(hikari);
    };

    private final ShardDataSources shardDataSources;

    @Override
    public void bindTo(MeterRegistry registry) {
        shardDataSources.byName().forEach((name, shard) ->
                new DataSourcePoolMetrics(shard, HIKARI, name, Tags.empty()).bindTo(registry));
    }
}
