package androidx.sqlite.db;
public interface SupportSQLiteDatabase { void execSQL(String sql); String getPath(); int getVersion(); }
