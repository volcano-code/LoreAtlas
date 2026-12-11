package com.loreatlas.catalog;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Counts real application-issued JDBC executions, without replacing database results. */
@TestConfiguration(proxyBeanMethods=false)
public class SqlCountingConfiguration {
    static final AtomicInteger EXECUTIONS=new AtomicInteger();
    // Scoped to a single test thread; permits a deterministic concurrent commit between real reads.
    static final ThreadLocal<BiConsumer<String,Connection>> AFTER_EXECUTION = new ThreadLocal<>();
    private static final Set<String> EXECUTE_METHODS=Set.of("execute","executeQuery","executeUpdate","executeLargeUpdate","executeBatch","executeLargeBatch");
    @Bean static BeanPostProcessor countingDataSources() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if (!(bean instanceof DataSource dataSource)) return bean;
                return new DelegatingDataSource(dataSource) {
                    @Override public Connection getConnection() throws SQLException { return connection(super.getConnection()); }
                    @Override public Connection getConnection(String username,String password) throws SQLException { return connection(super.getConnection(username,password)); }
                };
            }
        };
    }
    private static Connection connection(Connection delegate) {
        return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)-> {
            try {
                Object result=method.invoke(delegate,args);
                String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : "";
                if (result instanceof CallableStatement statement) return statement(statement,CallableStatement.class,sql);
                if (result instanceof PreparedStatement statement) return statement(statement,PreparedStatement.class,sql);
                if (result instanceof Statement statement) return statement(statement,Statement.class,sql);
                return result;
            } catch (InvocationTargetException e) { throw e.getTargetException(); }
        });
    }
    private static Object statement(Statement delegate,Class<?> type,String preparedSql) {
        return Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(proxy,method,args)-> {
            if (EXECUTE_METHODS.contains(method.getName())) EXECUTIONS.incrementAndGet();
            try {
                Object result = method.invoke(delegate,args);
                var hook = AFTER_EXECUTION.get();
                if (hook != null && EXECUTE_METHODS.contains(method.getName())) {
                    String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : preparedSql;
                    hook.accept(sql, delegate.getConnection());
                }
                return result;
            }
            catch (InvocationTargetException e) { throw e.getTargetException(); }
        });
    }
}
