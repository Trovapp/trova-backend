package com.trova.backend.support;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 요청 스레드가 DB에 보내는 왕복을 센다. 문장 실행(execute*, batch는 한 번)과 COMMIT·ROLLBACK을 한 번씩 센다.
 * pgjdbc는 BEGIN을 첫 문장과 함께 보내고 setAutoCommit·setReadOnly는 따로 보내지 않으므로 세지 않는다.
 * 켠 스레드에서만 세므로 커밋 뒤 다른 스레드에서 도는 알림 전송은 들어가지 않는다.
 */
public final class DbRoundTrips {

    private static final ThreadLocal<List<String>> CURRENT = new ThreadLocal<>();
    private static final Set<String> EXECUTE = Set.of(
            "execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch");

    private DbRoundTrips() {
    }

    /** 이 스레드에서 세기 시작한다. 돌려받은 목록에 보낸 SQL과 COMMIT·ROLLBACK이 차례로 쌓인다. */
    public static List<String> start() {
        List<String> trips = new ArrayList<>();
        CURRENT.set(trips);
        return trips;
    }

    public static void stop() {
        CURRENT.remove();
    }

    private static void record(String what) {
        List<String> trips = CURRENT.get();
        if (trips != null) {
            trips.add(what);
        }
    }

    /** 테스트 컨텍스트의 DataSource를 세는 프록시로 감싼다. */
    @TestConfiguration
    public static class Config {
        @Bean
        static BeanPostProcessor dbRoundTripCounter() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource dataSource && !Proxy.isProxyClass(bean.getClass())) {
                        return proxy(DataSource.class, dataSource, (target, method, args) -> {
                            Object result = method.invoke(target, args);
                            return result instanceof Connection connection ? connection(connection) : result;
                        });
                    }
                    return bean;
                }
            };
        }
    }

    private static Connection connection(Connection connection) {
        return proxy(Connection.class, connection, (target, method, args) -> {
            String name = method.getName();
            if (name.equals("commit")) {
                record("COMMIT");
            } else if (name.equals("rollback") && (args == null || args.length == 0)) {
                record("ROLLBACK");
            }
            Object result = method.invoke(target, args);
            if (result instanceof Statement statement) {
                String sql = name.startsWith("prepare") && args != null && args.length > 0 ? (String) args[0] : null;
                return statement(statement, sql);
            }
            return result;
        });
    }

    private static Statement statement(Statement statement, String preparedSql) {
        List<Class<?>> sqlTypes = new ArrayList<>();
        for (Class<?> type : allInterfaces(statement.getClass())) {
            if (type.getName().startsWith("java.sql.")) {
                sqlTypes.add(type);
            }
        }
        return (Statement) Proxy.newProxyInstance(DbRoundTrips.class.getClassLoader(), sqlTypes.toArray(Class<?>[]::new),
                handler(statement, (target, method, args) -> {
                    if (EXECUTE.contains(method.getName())) {
                        String sql = args != null && args.length > 0 && args[0] instanceof String s ? s : preparedSql;
                        record(oneLine(sql) + (method.getName().contains("Batch") ? " [batch]" : ""));
                    }
                    return method.invoke(target, args);
                }));
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> result = new ArrayList<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) {
                collect(i, result);
            }
        }
        return result;
    }

    private static void collect(Class<?> type, List<Class<?>> result) {
        if (!result.contains(type)) {
            result.add(type);
            for (Class<?> parent : type.getInterfaces()) {
                collect(parent, result);
            }
        }
    }

    private static String oneLine(String sql) {
        return sql == null ? "?" : sql.replaceAll("\\s+", " ").trim();
    }

    private interface Call {
        Object invoke(Object target, Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, Call call) {
        return (T) Proxy.newProxyInstance(DbRoundTrips.class.getClassLoader(), new Class<?>[] {type}, handler(target, call));
    }

    private static InvocationHandler handler(Object target, Call call) {
        return (proxy, method, args) -> {
            try {
                return call.invoke(target, method, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
    }
}
