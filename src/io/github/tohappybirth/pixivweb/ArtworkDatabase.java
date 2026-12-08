package io.github.tohappybirth.pixivweb;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 已下载作品的去重库 (SQLite)。
 * 表 crawled_works 记录每个作品已保存的页数, 重启后据此跳过重复下载。
 */
public class ArtworkDatabase {

	private static final String TABLE = "crawled_works";

	private String jarpath;
	private Connection conn;

	public void setJarPath(String path) {
		this.jarpath = path;
	}

	public void load() {
		connect();
		createTable();
	}

	public void connect() {
		String url = "jdbc:sqlite:" + jarpath + "database.db";
		try {
			Class.forName("org.sqlite.JDBC");
			this.conn = DriverManager.getConnection(url);
		} catch (ClassNotFoundException | SQLException e) {
			System.out.println("连接数据库时失败.");
			System.exit(1);
		}
	}

	private void createTable() {
		String sql = "CREATE TABLE IF NOT EXISTS `" + TABLE + "` ("
				+ " `artwork_id` INTEGER NOT NULL,"
				+ " `page_count` INTEGER NOT NULL,"
				+ " PRIMARY KEY(`artwork_id`) );";
		try (Statement stmt = conn.createStatement()) {
			stmt.execute(sql);
		} catch (SQLException e) {
			System.out.println("创建数据表时失败.");
			System.exit(1);
		}
	}

	/** 已保存的页数, 0 表示没有记录 */
	public int getPageCount(int artworkId) {
		String sql = "SELECT `page_count` FROM `" + TABLE + "` WHERE `artwork_id`=?;";
		try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
			pstmt.setInt(1, artworkId);
			try (ResultSet rs = pstmt.executeQuery()) {
				return rs.next() ? rs.getInt("page_count") : 0;
			}
		} catch (SQLException e) {
			// 不能返回 0: 那等于"从没下载过", 会让整张榜单重新爬一遍
			throw new IllegalStateException("查询已爬取记录失败: " + e.getMessage(), e);
		}
	}

	public void save(int artworkId, int pageCount) {
		String sql = "INSERT OR REPLACE INTO `" + TABLE + "` (`artwork_id`, `page_count`) VALUES (?, ?);";
		try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
			pstmt.setInt(1, artworkId);
			pstmt.setInt(2, pageCount);
			pstmt.executeUpdate();
		} catch (SQLException e) {
			e.printStackTrace();
		}
	}
}
