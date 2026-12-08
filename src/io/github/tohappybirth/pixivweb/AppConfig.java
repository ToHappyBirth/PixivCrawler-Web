package io.github.tohappybirth.pixivweb;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

public class AppConfig {
	public Map<String, Object> map = new LinkedHashMap<String, Object>();
	private String path; // 这个路径指配置文件名
	private String jarpath;
	private File file;

	public AppConfig(String path) {
		this.path = path;
	}

	public void setJarPath(String path) {
		this.jarpath = path;
	}

	@SuppressWarnings("unchecked")
	public void load(String path) {
		if (file == null) {
			file = new File(jarpath + path);
		}
		try (InputStream in = new FileInputStream(file)) {
			Object loaded = new Yaml().load(in);
			// 空文件时 yaml.load 返回 null, 不能把 map 置 null (后续所有 get 都会 NPE)
			this.map = (loaded instanceof Map) ? (Map<String, Object>) loaded : new LinkedHashMap<>();
		} catch (FileNotFoundException e1) {
			System.out.print("配置文件未找到.");
			this.map = new LinkedHashMap<>();
		} catch (IOException e) {
			System.out.println("读取配置文件失败: " + e.getMessage());
			if (this.map == null) this.map = new LinkedHashMap<>();
		}
	}

	public synchronized void save(String path) {
		DumperOptions options = new DumperOptions();
		options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
		options.setPrettyFlow(true);
		Yaml yaml = new Yaml(options);
		Map<String, Object> data = this.map == null ? new LinkedHashMap<>() : this.map;
		// 先写临时文件再原子替换: 避免写一半被中断导致 config.yml 变空
		File tmp = new File(file.getAbsolutePath() + ".tmp");
		try {
			File parent = file.getAbsoluteFile().getParentFile();
			if (parent != null) parent.mkdirs();
			try (FileWriter writer = new FileWriter(tmp)) {
				yaml.dump(data, writer);
			}
			try {
				java.nio.file.Files.move(tmp.toPath(), file.toPath(),
						java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				return;
			} catch (IOException moveFailed) {
				// Docker 里 config.yml 是单文件 bind mount, 挂载点不能被 rename 覆盖 (Resource busy),
				// 这种情况下退化为原地覆盖写
				try (FileWriter writer = new FileWriter(file)) {
					yaml.dump(data, writer);
				}
			}
		} catch (IOException e) {
			System.err.println("保存配置文件失败: " + e.getMessage());
		} finally {
			if (tmp.exists() && !tmp.delete()) tmp.deleteOnExit();
		}
	}

	public void saveDefaultConfig(String path) {
		if (file == null) {
			file = new File(jarpath + path);
		}
		if (file.exists())
			return;
		// 从jar包内获取配置文件流
		try (InputStream in = AppConfig.class.getClassLoader().getResourceAsStream(path)) {
			if (in == null) {
				System.out.println("jar 内缺少默认配置: " + path);
				return;
			}
			File parent = file.getAbsoluteFile().getParentFile();
			if (parent != null) parent.mkdirs();
			try (FileOutputStream out = new FileOutputStream(file)) {
				byte[] bytes = new byte[8192];
				int count;
				while ((count = in.read(bytes)) != -1) {
					out.write(bytes, 0, count);// 将数据写入插件文件
				}
			}
			System.out.println("未找到配置文件，已自动为您生成，请将其配置好后重新运行此程序.");
			System.exit(1);
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	public void Save() {
		this.save(this.path);
	}

	public void Reload() {
		this.load(this.path);
	}

	@SuppressWarnings("unchecked")
	public Object getValue(String path) { // 从指定路径获取类型
		if (path.equals(".")) { // 表示根路径
			return this.map;
		}
		if (!path.contains(".")) { // 只有一个 key, 直接从 map 获取值
			return this.map.get(path);
		}
		// 不止一个 key: 逐级下钻, 中间节点缺失时返回 null 而不是 NPE
		Object cur = this.map;
		for (String key : path.split("\\.")) {
			if (!(cur instanceof Map)) return null;
			cur = ((Map<String, Object>) cur).get(key);
			if (cur == null) return null;
		}
		return cur;
	}

	public String getString(String path) { // 从指定路径获取String, 缺失时返回空串而不是 NPE
		Object value = this.getValue(path);
		return value == null ? "" : value.toString();
	}

	@SuppressWarnings("unchecked")
	public List<String> getList(String path) { // 从指定路径获取List
		Object value = this.getValue(path);
		return (value instanceof List) ? (List<String>) value : new ArrayList<String>();
	}

	@SuppressWarnings("unchecked")
	public List<String> getKey(String path) { // 从指定路径获取所有子健
		List<String> value = new ArrayList<String>();
		Object node = this.getValue(path);
		if (!(node instanceof Map)) return value;
		for (String key : ((Map<String, Object>) node).keySet()) {
			value.add(key);
		}
		return value;
	}

	public List<String> getKeyOfValue(String value) { // 通过值查找键
		List<String> keyList = new ArrayList<>();
		for (String key : map.keySet()) {
			String strvalue = String.valueOf(map.get(key)); // 将类型(Integer)转化为String
			if (strvalue.equals(value)) {
				keyList.add(key);
			}
		}
		return keyList;
	}

	public boolean getBoolean(String path) {
		Object value = this.getValue(path);
		return value instanceof Boolean && (Boolean) value;
	}

	@SuppressWarnings("unchecked")
	public synchronized void setValue(String path, Object value) {
		if (path.equals(".")) { // 表示根路径
			this.map = (Map<String, Object>) value;
		} else if (path.contains(".")) { // 不止一个key
			String[] keys = path.split("\\.");// 分割路径, "."是转义字符必须加\\
			Map<String, Object> cache = this.map;
			for (int i = 0; i < keys.length - 1; i++) {
				Object child = cache.get(keys[i]);
				if (!(child instanceof Map)) {
					// 中间节点不存在时自动创建, 否则新增 profile.* 这类配置会 NPE
					Map<String, Object> created = new LinkedHashMap<String, Object>();
					cache.put(keys[i], created);
					child = created;
				}
				cache = (Map<String, Object>) child;
			}
			cache.put(keys[keys.length - 1], value);
		} else { // 只有一个key, 直接放入值
			map.put(path, value);
		}
	}
}
