package com.cabin;

import static com.cabin.Fields.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class Store implements InitializingBean {
    private final JdbcTemplate db;
    private final DataSource dataSource;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    Store(JdbcTemplate db, DataSource dataSource, ObjectMapper json, TransactionTemplate transactions) {
        this.db = db;
        this.dataSource = dataSource;
        this.json = json;
        this.transactions = transactions;
    }

    @Override
    public void afterPropertiesSet() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V001.sql")).execute(dataSource);
    }

    <T> T change(Supplier<T> operation) {
        return transactions.execute(status -> {
            db.queryForObject("SELECT lock_id FROM cabin_lock WHERE lock_id = 1 FOR UPDATE", Integer.class);
            return operation.get();
        });
    }

    void ready() {
        db.queryForObject("SELECT 1", Integer.class);
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize cabin data", e);
        }
    }

    private Map<String, Object> decode(String value) {
        try {
            return json.readValue(value, MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read cabin data", e);
        }
    }

    Optional<Map<String, Object>> find(String kind, String id) {
        return db.query("SELECT payload FROM cabin_record WHERE kind=? AND record_id=?",
                (r, i) -> decode(r.getString(1)), kind, id).stream().findFirst();
    }

    Map<String, Object> get(String kind, String id) {
        return find(kind, id).orElseThrow(() -> new Problem(404, "NOT_FOUND", "找不到 " + kind + " " + id));
    }

    List<Map<String, Object>> all(String kind) {
        return db.query("SELECT payload FROM cabin_record WHERE kind=? ORDER BY record_id",
                (r, i) -> decode(r.getString(1)), kind);
    }

    List<Map<String, Object>> bucket(String kind, String bucket) {
        return db.query("SELECT payload FROM cabin_record WHERE kind=? AND bucket=? ORDER BY record_id",
                (r, i) -> decode(r.getString(1)), kind, bucket);
    }

    void put(String kind, String id, Map<String, Object> payload) {
        put(kind, id, "", payload);
    }

    void put(String kind, String id, String bucket, Map<String, Object> payload) {
        String encoded = encode(payload);
        int updated = db.update("UPDATE cabin_record SET bucket=?,payload=? WHERE kind=? AND record_id=?",
                bucket, encoded, kind, id);
        if (updated == 0) insert(kind, id, bucket, payload);
    }

    void insert(String kind, String id, String bucket, Map<String, Object> payload) {
        db.update("INSERT INTO cabin_record (kind,record_id,bucket,payload) VALUES (?,?,?,?)",
                kind, id, bucket, encode(payload));
    }

    void batch(String kind, String bucket, Map<String, Map<String, Object>> rows) {
        db.batchUpdate("INSERT INTO cabin_record (kind,record_id,bucket,payload) VALUES (?,?,?,?)",
                rows.entrySet().stream()
                        .map(entry -> new Object[]{kind, entry.getKey(), bucket, encode(entry.getValue())}).toList());
    }

    void delete(String kind, String id) {
        db.update("DELETE FROM cabin_record WHERE kind=? AND record_id=?", kind, id);
    }
}
