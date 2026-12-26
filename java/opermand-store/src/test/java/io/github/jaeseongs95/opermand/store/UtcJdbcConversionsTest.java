package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.BeanPostProcessor;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Behavioral tests for {@link UtcJdbcConversions}, verifying DataSource wrapping, lifecycle closing,
 * CallableStatement/Statement proxying, and ResultSet timestamp column extraction by index and label.
 */
@VeridgerKind("UNIT")
class UtcJdbcConversionsTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4117")
    @Test
    @DisplayName("BeanPostProcessor wraps DataSource once and leaves already-wrapped or non-DataSource beans unchanged")
    void beanPostProcessorWrapsDataSourceOnce() {
        BeanPostProcessor processor = UtcJdbcConversions.utcTimestampDataSourcePostProcessor();
        DataSource raw = Mockito.mock(DataSource.class);

        Object wrapped = processor.postProcessAfterInitialization(raw, "dataSource");
        assertThat(wrapped).isInstanceOf(UtcJdbcConversions.UtcTimestampDataSource.class);

        Object secondPass = processor.postProcessAfterInitialization(wrapped, "dataSource");
        assertThat(secondPass).isSameAs(wrapped);

        Object other = "plain-bean";
        assertThat(processor.postProcessAfterInitialization(other, "other")).isSameAs(other);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4118")
    @Test
    @DisplayName("UtcTimestampDataSource delegates close for AutoCloseable delegates and propagates RuntimeException, InterruptedException, and checked exceptions")
    void closeDelegatesAndTranslatesExceptions() throws Exception {
        // Non-AutoCloseable delegate: close is a safe no-op
        DataSource nonCloseable = Mockito.mock(DataSource.class);
        new UtcJdbcConversions.UtcTimestampDataSource(nonCloseable).close();

        // AutoCloseable normal close
        DataSource ok = Mockito.mock(DataSource.class, Mockito.withSettings().extraInterfaces(AutoCloseable.class));
        new UtcJdbcConversions.UtcTimestampDataSource(ok).close();
        Mockito.verify((AutoCloseable) ok).close();

        // RuntimeException propagates unchanged
        DataSource runtimeFail = Mockito.mock(DataSource.class, Mockito.withSettings().extraInterfaces(AutoCloseable.class));
        IllegalArgumentException runtimeEx = new IllegalArgumentException("boom");
        Mockito.doThrow(runtimeEx).when((AutoCloseable) runtimeFail).close();
        assertThatThrownBy(() -> new UtcJdbcConversions.UtcTimestampDataSource(runtimeFail).close())
                .isSameAs(runtimeEx);

        // InterruptedException restores interrupt status and wraps in IllegalStateException
        DataSource interrupted = Mockito.mock(DataSource.class, Mockito.withSettings().extraInterfaces(AutoCloseable.class));
        Mockito.doThrow(new InterruptedException("stop")).when((AutoCloseable) interrupted).close();
        try {
            assertThatThrownBy(() -> new UtcJdbcConversions.UtcTimestampDataSource(interrupted).close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            // Clear the flag if an assertion above failed before consuming it.
            if (Thread.currentThread().isInterrupted()) {
                assertThat(Thread.interrupted()).isTrue();
            }
        }

        // Checked Exception wraps in IllegalStateException
        DataSource checkedFail = Mockito.mock(DataSource.class, Mockito.withSettings().extraInterfaces(AutoCloseable.class));
        Mockito.doThrow(new IOException("io-close")).when((AutoCloseable) checkedFail).close();
        assertThatThrownBy(() -> new UtcJdbcConversions.UtcTimestampDataSource(checkedFail).close())
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(IOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4119")
    @Test
    @DisplayName("Proxies getConnection(user, pass), CallableStatement, Statement, and routes TIMESTAMP ResultSet.getObject by index or label to LocalDateTime")
    void proxiesStatementsAndResultSetTimestampLookups() throws SQLException {
        DataSource delegateDs = Mockito.mock(DataSource.class);
        Connection delegateConn = Mockito.mock(Connection.class);
        CallableStatement delegateCall = Mockito.mock(CallableStatement.class);
        PreparedStatement delegatePs = Mockito.mock(PreparedStatement.class);
        Statement delegateStmt = Mockito.mock(Statement.class);
        ResultSet delegateRs = Mockito.mock(ResultSet.class);
        ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);

        Mockito.when(delegateDs.getConnection("user", "pass")).thenReturn(delegateConn);
        Mockito.when(delegateConn.prepareCall("{call demo()}")).thenReturn(delegateCall);
        Mockito.when(delegateConn.prepareStatement("SELECT 1")).thenReturn(delegatePs);
        Mockito.when(delegateConn.createStatement()).thenReturn(delegateStmt);
        Mockito.when(delegateCall.executeQuery()).thenReturn(delegateRs);
        Mockito.when(delegateRs.getMetaData()).thenReturn(meta);

        // 4 columns:
        // 1: TIMESTAMP with label "created_at"
        // 2: TIMESTAMP with empty label, falls back to columnName "updated_at"
        // 3: VARCHAR with null label and null columnName -> ""
        // 4: VARCHAR with label "name"
        Mockito.when(meta.getColumnCount()).thenReturn(4);
        Mockito.when(meta.getColumnType(1)).thenReturn(Types.TIMESTAMP);
        Mockito.when(meta.getColumnLabel(1)).thenReturn("CREATED_AT");
        Mockito.when(meta.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        Mockito.when(meta.getColumnLabel(2)).thenReturn("");
        Mockito.when(meta.getColumnName(2)).thenReturn("UPDATED_AT");
        Mockito.when(meta.getColumnType(3)).thenReturn(Types.VARCHAR);
        Mockito.when(meta.getColumnLabel(3)).thenReturn(null);
        Mockito.when(meta.getColumnName(3)).thenReturn(null);
        Mockito.when(meta.getColumnType(4)).thenReturn(Types.VARCHAR);
        Mockito.when(meta.getColumnLabel(4)).thenReturn("NAME");

        LocalDateTime createdAt = LocalDateTime.of(2026, 3, 8, 2, 30, 0);
        LocalDateTime updatedAt = LocalDateTime.of(2026, 11, 1, 1, 30, 0);
        Mockito.when(delegateRs.getObject(1, LocalDateTime.class)).thenReturn(createdAt);
        Mockito.when(delegateRs.getObject("created_at", LocalDateTime.class)).thenReturn(createdAt);
        Mockito.when(delegateRs.getObject("updated_at", LocalDateTime.class)).thenReturn(updatedAt);
        Mockito.when(delegateRs.getObject("name")).thenReturn("alice");
        Mockito.when(delegateRs.getObject("unknown_col")).thenReturn("fallback");
        Mockito.when(delegateRs.getObject(0)).thenReturn("zero");
        Mockito.when(delegateRs.getObject(5)).thenReturn("oob");
        Mockito.when(delegateRs.getObject(4, String.class)).thenReturn("typed");

        try (UtcJdbcConversions.UtcTimestampDataSource ds = new UtcJdbcConversions.UtcTimestampDataSource(delegateDs)) {
            Connection conn = ds.getConnection("user", "pass");
            CallableStatement call = conn.prepareCall("{call demo()}");
            assertThat(conn.prepareStatement("SELECT 1")).isNotNull();
            assertThat(conn.createStatement()).isNotNull();

            ResultSet rs = call.executeQuery();
            assertThat(invokesEquals(conn, conn)).isTrue();
            assertThat(invokesEquals(conn, delegateConn)).isFalse();
            assertThat(conn.hashCode()).isEqualTo(System.identityHashCode(conn));
            assertThat(conn.toString()).isEqualTo(delegateConn.toString());
            assertThat(invokesEquals(call, call)).isTrue();
            assertThat(call.hashCode()).isEqualTo(System.identityHashCode(call));
            assertThat(call.getConnection()).isSameAs(conn);
            assertThat(invokesEquals(rs, rs)).isTrue();
            assertThat(rs.hashCode()).isEqualTo(System.identityHashCode(rs));
            assertThat(rs.getStatement()).isSameAs(call);
            assertThat(rs.getObject(1)).isEqualTo(createdAt);
            assertThat(rs.getObject("created_at")).isEqualTo(createdAt);
            assertThat(rs.getObject("updated_at")).isEqualTo(updatedAt);
            assertThat(rs.getObject("name")).isEqualTo("alice");
            assertThat(rs.getObject("unknown_col")).isEqualTo("fallback");
            assertThat(rs.getObject(0)).isEqualTo("zero");
            assertThat(rs.getObject(5)).isEqualTo("oob");
            assertThat(rs.getObject(4, String.class)).isEqualTo("typed");

            Mockito.verify(delegateRs).getObject(1, LocalDateTime.class);
            Mockito.verify(delegateRs).getObject("created_at", LocalDateTime.class);
            Mockito.verify(delegateRs).getObject("updated_at", LocalDateTime.class);
            Mockito.verify(delegateRs).getObject("name");
            Mockito.verify(delegateRs).getObject("unknown_col");
            Mockito.verify(delegateRs).getObject(4, String.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4120")
    @Test
    @DisplayName("Proxy handlers enforce Object-method defaults, arity checks on getConnection/getStatement, and non-proxy fallbacks")
    void proxyHandlersEnforceObjectMethodAndFallbackContracts() throws Throwable {
        DataSource delegateDs = Mockito.mock(DataSource.class);
        Connection delegateConn = Mockito.mock(Connection.class);
        CallableStatement delegateCall = Mockito.mock(CallableStatement.class);
        PreparedStatement delegatePs = Mockito.mock(PreparedStatement.class);
        ResultSet delegateRs = Mockito.mock(ResultSet.class);

        Mockito.when(delegateDs.getConnection()).thenReturn(delegateConn);
        Mockito.when(delegateConn.prepareCall("{call demo()}")).thenReturn(delegateCall);
        Mockito.when(delegateConn.prepareStatement("SELECT 1")).thenReturn(delegatePs);
        Mockito.when(delegateCall.executeQuery()).thenReturn(delegateRs);

        try (UtcJdbcConversions.UtcTimestampDataSource ds = new UtcJdbcConversions.UtcTimestampDataSource(delegateDs)) {
            Connection conn = ds.getConnection();
            CallableStatement call = conn.prepareCall("{call demo()}");
            ResultSet rs = call.executeQuery();

            InvocationHandler connHandler = Proxy.getInvocationHandler(conn);
            Method equalsMethod = Object.class.getMethod("equals", Object.class);
            assertThat(connHandler.invoke(conn, equalsMethod, null)).isEqualTo(Boolean.FALSE);
            assertThat(connHandler.invoke(conn, equalsMethod, new Object[0])).isEqualTo(Boolean.FALSE);

            Method getClassMethod = Object.class.getMethod("getClass");
            assertThat(connHandler.invoke(conn, getClassMethod, null)).isEqualTo(delegateConn.getClass());

            Method prepareStmtMethod = Connection.class.getMethod("prepareStatement", String.class);
            PreparedStatement fallbackPs = (PreparedStatement) connHandler.invoke(
                new Object(), prepareStmtMethod, new Object[] {"SELECT 1"});
            assertThat(fallbackPs.getConnection()).isSameAs(delegateConn);

            InvocationHandler stmtHandler = Proxy.getInvocationHandler(call);
            Method getConnMethod = Statement.class.getMethod("getConnection");
            assertThat(stmtHandler.invoke(call, getConnMethod, new Object[0])).isSameAs(conn);
            assertThatThrownBy(() -> stmtHandler.invoke(call, getConnMethod, new Object[] {"unexpected"}))
                .isInstanceOf(IllegalArgumentException.class);

            Method executeQueryMethod = PreparedStatement.class.getMethod("executeQuery");
            ResultSet fallbackRs = (ResultSet) stmtHandler.invoke(new Object(), executeQueryMethod, null);
            assertThat(fallbackRs.getStatement()).isSameAs(delegateCall);

            InvocationHandler rsHandler = Proxy.getInvocationHandler(rs);
            Method getStmtMethod = ResultSet.class.getMethod("getStatement");
            assertThat(rsHandler.invoke(rs, getStmtMethod, new Object[0])).isSameAs(call);
            assertThatThrownBy(() -> rsHandler.invoke(rs, getStmtMethod, new Object[] {"unexpected"}))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static boolean invokesEquals(Object receiver, Object other) {
        return receiver.equals(other);
    }
}
