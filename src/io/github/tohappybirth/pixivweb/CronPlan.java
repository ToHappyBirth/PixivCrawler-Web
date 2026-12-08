package io.github.tohappybirth.pixivweb;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.TreeSet;

/**
 * 极简 5 段 Cron 解析器 (分 时 日 月 周), 仅供本地定时任务使用, 不引入第三方依赖。
 * 支持: * ? 列表(1,5) 区间(1-10) 步长(* /5, 1-10/2, 5/10), 月/周支持英文缩写 (JAN, MON)。
 * 周字段 0 和 7 都表示周日, 1 表示周一。
 */
public final class CronPlan {

	private static final String[] MONTH_NAMES = {
			"JAN", "FEB", "MAR", "APR", "MAY", "JUN",
			"JUL", "AUG", "SEP", "OCT", "NOV", "DEC"
	};
	private static final String[] DOW_NAMES = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};

	private final TreeSet<Integer> minutes = new TreeSet<>();
	private final TreeSet<Integer> hours = new TreeSet<>();
	private final TreeSet<Integer> daysOfMonth = new TreeSet<>();
	private final TreeSet<Integer> months = new TreeSet<>();
	private final TreeSet<Integer> daysOfWeek = new TreeSet<>();
	private final boolean domWildcard;
	private final boolean dowWildcard;

	private CronPlan(String[] parts) {
		this.domWildcard = isWildcard(parts[2]);
		this.dowWildcard = isWildcard(parts[4]);
		parseField(parts[0], 0, 59, null, minutes, "分");
		parseField(parts[1], 0, 23, null, hours, "时");
		parseField(parts[2], 1, 31, null, daysOfMonth, "日");
		parseField(parts[3], 1, 12, MONTH_NAMES, months, "月");
		parseField(parts[4], 0, 7, DOW_NAMES, daysOfWeek, "周");
		// 7 也代表周日, 统一归并到 0
		if (daysOfWeek.remove(7)) daysOfWeek.add(0);
	}

	public static CronPlan parse(String text) {
		if (text == null || text.trim().isEmpty()) {
			throw new IllegalArgumentException("定时计划不能为空");
		}
		String[] parts = text.trim().split("\\s+");
		if (parts.length != 5) {
			throw new IllegalArgumentException("定时计划需为 5 段: 分 时 日 月 周 (例如 0 3 * * *)");
		}
		return new CronPlan(parts);
	}

	private static boolean isWildcard(String field) {
		return field.startsWith("*") || field.startsWith("?");
	}

	private static void parseField(String field, int min, int max, String[] names,
			TreeSet<Integer> out, String label) {
		for (String raw : field.split(",")) {
			String part = raw.trim();
			if (part.isEmpty()) throw new IllegalArgumentException(label + " 字段格式错误: " + field);

			int step = 1;
			int slash = part.indexOf('/');
			if (slash >= 0) {
				try {
					step = Integer.parseInt(part.substring(slash + 1).trim());
				} catch (NumberFormatException e) {
					throw new IllegalArgumentException(label + " 字段步长不是数字: " + field);
				}
				if (step <= 0) throw new IllegalArgumentException(label + " 字段步长必须大于 0: " + field);
				part = part.substring(0, slash).trim();
			}

			int start;
			int end;
			if (part.equals("*") || part.equals("?")) {
				start = min;
				end = max;
			} else if (part.contains("-")) {
				String[] range = part.split("-", 2);
				start = parseValue(range[0], names, label, field);
				end = parseValue(range[1], names, label, field);
			} else {
				start = parseValue(part, names, label, field);
				// "5/10" 表示从 5 开始按步长取到最大值
				end = slash >= 0 ? max : start;
			}

			if (start < min || end > max || start > end) {
				throw new IllegalArgumentException(label + " 字段超出范围 (" + min + "-" + max + "): " + field);
			}
			for (int v = start; v <= end; v += step) out.add(v);
		}
	}

	private static int parseValue(String token, String[] names, String label, String field) {
		String t = token == null ? "" : token.trim().toUpperCase();
		if (names != null) {
			for (int i = 0; i < names.length; i++) {
				if (names[i].equals(t)) return label.equals("月") ? i + 1 : i;
			}
		}
		try {
			return Integer.parseInt(t);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(label + " 字段无法识别: " + field);
		}
	}

	/**
	 * 下一次触发时间 (毫秒时间戳); 一年内不会触发时返回 -1。
	 * 秒始终按 0 处理, 所以实际执行时间就是整分。
	 */
	public long nextAfter(long afterMillis) {
		ZoneId zone = ZoneId.systemDefault();
		ZonedDateTime from = Instant.ofEpochMilli(afterMillis).atZone(zone)
				.withSecond(0).withNano(0).plusMinutes(1);
		LocalDate startDate = from.toLocalDate();
		// 每年至少触发一次的计划一定能在 366 天内找到, 超过则视为无效
		for (int i = 0; i < 366; i++) {
			LocalDate date = startDate.plusDays(i);
			if (!months.contains(date.getMonthValue()) || !dayMatches(date)) continue;
			int firstHour = i == 0 ? from.getHour() : 0;
			for (int h : hours) {
				if (h < firstHour) continue;
				int firstMinute = (i == 0 && h == from.getHour()) ? from.getMinute() : 0;
				for (int m : minutes) {
					if (m < firstMinute) continue;
					return date.atTime(h, m).atZone(zone).toInstant().toEpochMilli();
				}
			}
		}
		return -1;
	}

	/** 标准 Cron 语义: 日和周都被限定时取"或", 否则取"与" */
	private boolean dayMatches(LocalDate date) {
		boolean domMatch = daysOfMonth.contains(date.getDayOfMonth());
		boolean dowMatch = daysOfWeek.contains(date.getDayOfWeek().getValue() % 7);
		if (domWildcard && dowWildcard) return true;
		if (domWildcard) return dowMatch;
		if (dowWildcard) return domMatch;
		return domMatch || dowMatch;
	}
}
