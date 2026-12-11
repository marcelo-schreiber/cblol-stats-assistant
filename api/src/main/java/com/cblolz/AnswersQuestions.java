package com.cblolz;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;

/**
 * Beans of a run that answers questions: the safe SQL executor and the analyst (the web app, and
 * the ask and eval commands). A command that only builds data (ingest, transform) turns them off in
 * its own profile file with {@code cblolz.answers-questions: false}; a new command needs no change
 * here or in any class, only its own profile file.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnBooleanProperty(name = "cblolz.answers-questions", matchIfMissing = true)
public @interface AnswersQuestions {}
