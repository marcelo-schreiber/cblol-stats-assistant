package com.cblolz.api;

import com.cblolz.AnswersQuestions;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;

/**
 * Beans of the HTTP API: only in a web run (the commands set {@code web-application-type: none})
 * that answers questions (the API needs the analyst).
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@AnswersQuestions
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@interface ServesApi {}
