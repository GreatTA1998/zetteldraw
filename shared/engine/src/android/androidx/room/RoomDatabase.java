package androidx.room;
import androidx.sqlite.db.SupportSQLiteDatabase;
import java.util.concurrent.Callable;
public abstract class RoomDatabase {
    public void runInTransaction(Runnable body) { body.run(); }
    public <V> V runInTransaction(Callable<V> body) { try { return body.call(); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new RuntimeException(e); } }
    public abstract static class Callback { public void onCreate(SupportSQLiteDatabase db) {} public void onOpen(SupportSQLiteDatabase db) {} public void onDestructiveMigration(SupportSQLiteDatabase db) {} }
    public static class Builder<T extends RoomDatabase> {
        public Builder<T> allowMainThreadQueries() { return this; }
        public Builder<T> addMigrations(Object... m) { return this; }
        public Builder<T> addCallback(Callback c) { return this; }
        public T build() { throw new UnsupportedOperationException("Room is not available in the browser"); }
    }
}
