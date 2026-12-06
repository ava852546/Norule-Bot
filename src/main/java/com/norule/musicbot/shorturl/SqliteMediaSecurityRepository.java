package com.norule.musicbot.shorturl;

import com.norule.musicbot.storage.sqlite.SqliteDatabase;

import java.nio.file.Path;

public final class SqliteMediaSecurityRepository extends JdbcMediaSecurityRepository {
    public SqliteMediaSecurityRepository(Path dbFilePath) {
        super(new SqliteDatabase(dbFilePath));
    }
}
