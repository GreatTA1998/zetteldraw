package androidx.room;
import android.content.Context;
public final class Room { public static <T extends RoomDatabase> RoomDatabase.Builder<T> databaseBuilder(Context c, Class<T> k, String name) { return new RoomDatabase.Builder<>(); } }
