package io.github.tohappybirth.pixivweb;

import java.io.File;

public class FileTools {

	public static File ensureDirectory(String folderPath) {// 创建文件夹
		File folder = new File(folderPath);
		folder.mkdirs();
		return folder;
	}
}
