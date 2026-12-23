package dev.ledgerline.payments.store;

import java.sql.SQLException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/** Tells "the database is unavailable, try again" apart from "this statement is wrong". */
public final class DatabaseTrouble {
    private DatabaseTrouble() {
    }

    public static boolean causes(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            // TransactionSystemException is what a failed rollback looks like: the connection died midway.
            if (t instanceof DataAccessResourceFailureException || t instanceof TransientDataAccessException
                    || t instanceof CannotCreateTransactionException || t instanceof TransactionSystemException) return true;
            // 08 connection lost, 53 out of resources, 57 server shutting down.
            if (t instanceof SQLException s && s.getSQLState() != null && s.getSQLState().matches("(08|53|57).*")) return true;
        }
        return false;
    }
}
