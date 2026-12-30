package com.termux.app;

import com.termux.x11.LorieApp;

/**
 * Base of TermuxApplication when Termux:X11 is built in: its activities expect the application
 * object to be a LorieApp, and LorieApp.onCreate() sets up X11's preferences and notifications.
 */
public class TermuxApplicationBase extends LorieApp {
}
