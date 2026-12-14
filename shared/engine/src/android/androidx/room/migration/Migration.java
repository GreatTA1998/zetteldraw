package androidx.room.migration;
import androidx.sqlite.db.SupportSQLiteDatabase;
public abstract class Migration { public Migration(int from, int to) {} public abstract void migrate(SupportSQLiteDatabase db); }
