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

// the pools ShardingSphere opens to each shard. Spring sees only the pool in front of ShardingSphere,
// so these are bound here with Spring Boot's own binder: jdbc.connections.active{name="ds_0"} and so on
@Component
@RequiredArgsConstructor
public class ShardPoolMetrics implements MeterBinder {

    // ShardingSphere wraps each Hikari pool; the unwrapper reaches it through JDBC's unwrap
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
