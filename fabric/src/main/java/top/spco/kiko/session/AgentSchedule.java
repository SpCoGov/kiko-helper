package top.spco.kiko.session;

import com.google.gson.JsonObject;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Set;

import static top.spco.kiko.session.AgentStore.*;

/** 以服务器当地时间解释输入，持久化原始日历锚点和时区。等待时刻用 UTC 毫秒比较。 */
public record AgentSchedule(String start, String frequency, String zone) {
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> FREQUENCIES = Set.of("once","daily","weekdays","weekly");
    public static String zoneName() { return ZoneId.systemDefault().getId(); }
    public static String show(long at) {
        return DISPLAY.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()));
    }

    static AgentSchedule parse(JsonObject args) {
        String value=str(args,"start_at").replace(' ','T');
        String cycle=str(args,"schedule");
        if(cycle.isEmpty())cycle="once";
        if(!FREQUENCIES.contains(cycle))throw new IllegalArgumentException("请选择单次、每天、工作日或每周。");
        if(value.isEmpty()){
            if(!cycle.equals("once"))throw new IllegalArgumentException("日历重复需要填写首次启动时间。");
            return new AgentSchedule("","once",zoneName());
        }
        if(num(args,"seconds")!=0 || !cycle.equals("once") && num(args,"repeat_seconds")!=0)
            throw new IllegalArgumentException("定时启动和延迟二选一，日历重复不能同时设置间隔重复。");
        try {
            if((cycle.equals("daily") || cycle.equals("weekdays")) && !value.contains("T"))
                value=LocalDate.now().atTime(LocalTime.parse(value)).toString();
            var time=LocalDateTime.parse(value).withNano(0);
            if(time.getYear()<1970 || time.getYear()>9999)throw new DateTimeException("year");
            return new AgentSchedule(time.toString(),cycle,zoneName());
        }catch(DateTimeException invalid){
            throw new IllegalArgumentException("请使用服务器时间，例如 2027-01-02T20:30。");
        }
    }

    static AgentSchedule from(JsonObject task) {
        return new AgentSchedule(str(task,"start_at"),str(task,"schedule"),str(task,"zone"));
    }

    long next(long now) {
        if(start.isEmpty())return 0;
        var anchor=LocalDateTime.parse(start);
        var tz=ZoneId.of(zone);
        if(frequency.equals("once")) {
            long at=anchor.atZone(tz).toInstant().toEpochMilli();
            if(at<=now)throw new IllegalArgumentException("启动时间已过，请选择未来的时间。");
            return at;
        }
        var today=Instant.ofEpochMilli(now).atZone(tz).toLocalDate();
        var day=today.isBefore(anchor.toLocalDate())?anchor.toLocalDate():today;
        // 逾期只补跑一次。后续从原始星期和时分计算，避免按完成时间累积偏移。
        for(int i=0;i<=7;i++,day=day.plusDays(1)){
            if(frequency.equals("weekdays") && day.getDayOfWeek().getValue()>5)continue;
            if(frequency.equals("weekly") && day.getDayOfWeek()!=anchor.getDayOfWeek())continue;
            long due=day.atTime(anchor.toLocalTime()).atZone(tz).toInstant().toEpochMilli();
            if(due>now)return due;
        }
        throw new IllegalArgumentException("无法计算下次启动时间。");
    }

    static void parseWait(JsonObject p,String raw) {
        if(raw.contains("T")){
            p.addProperty("start_at",raw);
            return;
        }
        var value=java.util.regex.Pattern.compile("([0-9]{1,9})(秒|分钟|分|小时|[smh])?").matcher(raw);
        if(!value.matches())throw new IllegalArgumentException("请用 300、5m、5分钟 或 2027-01-02T20:30 指定等待时间。");
        int factor=switch(value.group(2)==null?"":value.group(2)){
            case "m","分钟","分" -> 60;
            case "h","小时" -> 3600;
            default -> 1;
        };
        p.addProperty("seconds",Long.parseLong(value.group(1))*factor);
    }

    static long wake(JsonObject args,long now) {
        long seconds=num(args,"seconds");
        if(seconds<0 || seconds>315360000)throw new IllegalArgumentException("等待秒数应为 0 至 315360000。");
        var timer=parse(args);
        if(!timer.frequency.equals("once"))throw new IllegalArgumentException("等待只能设置一次唤醒。");
        long at=seconds>0 ? now+seconds*1000 : timer.next(now);
        if(at==0)throw new IllegalArgumentException("请指定等待秒数或未来的唤醒时间。");
        return at;
    }
}
