package androidx.room;
public @interface Index { String[] value() default {}; boolean unique() default false; String name() default ""; }
