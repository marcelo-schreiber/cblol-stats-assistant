package com.cblolz.api;

/** Body of every error of the API: a code in English and a sentence in Portuguese for the user. */
public record ApiError(String error, String message) {}
