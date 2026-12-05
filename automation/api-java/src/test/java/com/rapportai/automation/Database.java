package com.rapportai.automation;

import java.sql.Connection;
import java.sql.SQLException;

public final class Database {

	private Database() {
	}

	public static Connection open() throws SQLException {
		return java.sql.DriverManager.getConnection(StackConfig.jdbcUrl(), "support_core", StackConfig.dbPassword());
	}
}
