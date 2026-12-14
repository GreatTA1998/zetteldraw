package androidx.room;
public @interface Entity { String tableName() default ""; String[] primaryKeys() default {}; Index[] indices() default {}; }
