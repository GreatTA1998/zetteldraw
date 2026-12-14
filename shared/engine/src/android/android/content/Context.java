package android.content;
public interface Context {
    int MODE_PRIVATE = 0;
    Context getApplicationContext();
    SharedPreferences getSharedPreferences(String name, int mode);
    String getString(int id);
    String getString(int id, Object... args);
}
