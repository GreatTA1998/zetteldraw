package androidx.room;
public @interface Transaction { int onConflict() default 1; }
