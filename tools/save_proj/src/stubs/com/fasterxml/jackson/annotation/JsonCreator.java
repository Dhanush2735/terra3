package com.fasterxml.jackson.annotation;
public @interface JsonCreator { String value() default ""; boolean required() default false; }
