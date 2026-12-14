package androidx.room;
public @interface Dao { int onConflict() default 1; }
