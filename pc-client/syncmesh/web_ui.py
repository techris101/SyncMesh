"""SyncMesh local studio web UI & REST API (zero external dependencies)."""
from __future__ import annotations

import json
import logging
import threading
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Optional

logger = logging.getLogger("syncmesh.web_ui")

_MAX_BODY_BYTES = 1_048_576  # 1 MiB safety cap for local JSON requests
_NOT_FOUND = object()

_HTML_PAGE: str = r"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="color-scheme" content="dark">
  <title>SyncMesh Studio Deck</title>
  <link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'%3E%3Crect width='32' height='32' rx='8' fill='%230b0f17'/%3E%3Cpath d='M5 18h4l3-9 4 14 4-10 3 5h4' fill='none' stroke='%2322d3ee' stroke-width='2.6' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E">
  <style>
    /* =====================================================================
       SyncMesh Studio Dark Mode Tokens & Modern Web Platform Defaults
       ===================================================================== */
    :root {
      color-scheme: dark;

      --bg-canvas: #0b0f17;
      --bg-card: #131a26;
      --bg-well: #0e141f;
      --bg-elevated: #1a2436;
      --bg-hover: #212e45;

      --border-subtle: #243147;
      --border-strong: #354968;
      --border-focus: #22d3ee;

      --text-primary: #f1f5f9;
      --text-secondary: #9fb0c7;
      --text-muted: #7c8fa8;

      --accent-cyan: #22d3ee;
      --accent-cyan-dim: rgba(34, 211, 238, 0.16);
      --accent-cyan-glow: rgba(34, 211, 238, 0.32);
      --accent-amber: #f59e0b;
      --accent-amber-dim: rgba(245, 158, 11, 0.16);
      --accent-green: #10b981;
      --accent-green-dim: rgba(16, 185, 129, 0.16);
      --accent-red: #ef4444;
      --accent-red-dim: rgba(239, 68, 68, 0.16);

      --brand-accent: var(--accent-cyan);
      accent-color: var(--brand-accent);

      --scrollbar-track: #0e141f;
      --scrollbar-thumb: #4a5f7d;
      scrollbar-color: var(--scrollbar-thumb) var(--scrollbar-track);

      --font-sans: "Segoe UI", system-ui, -apple-system, BlinkMacSystemFont, sans-serif;
      --font-mono: "Cascadia Mono", "Consolas", ui-monospace, SFMono-Regular, monospace;

      --radius-sm: 6px;
      --radius-md: 10px;
      --radius-lg: 14px;
      --shadow-card: 0 8px 24px rgba(0, 0, 0, 0.35), inset 0 1px 0 rgba(255, 255, 255, 0.04);
    }

    /* Scrollbar fallback only when standard scrollbar-color is unsupported */
    @supports not (scrollbar-color: auto) {
      :root, * {
        scrollbar-width: auto;
      }
      ::-webkit-scrollbar {
        width: 10px;
        height: 10px;
      }
      ::-webkit-scrollbar-track {
        background: var(--scrollbar-track);
      }
      ::-webkit-scrollbar-thumb {
        background: var(--scrollbar-thumb);
        border-radius: 999px;
      }
    }

    *, *::before, *::after {
      box-sizing: border-box;
    }

    html, body {
      margin: 0;
      padding: 0;
      background: var(--bg-canvas);
      color: var(--text-primary);
      font-family: var(--font-sans);
      font-size: 14px;
      line-height: 1.45;
      -webkit-font-smoothing: antialiased;
    }

    body {
      min-height: 100dvh;
      background-image:
        radial-gradient(circle at 12% 0%, rgba(34, 211, 238, 0.07), transparent 42%),
        radial-gradient(circle at 88% 4%, rgba(245, 158, 11, 0.05), transparent 36%);
    }

    .mono {
      font-family: var(--font-mono);
      font-variant-numeric: tabular-nums;
    }

    .sr-only {
      position: absolute !important;
      clip-path: inset(50%) !important;
      overflow: hidden !important;
      width: 1px !important;
      height: 1px !important;
      margin: -1px !important;
      padding: 0 !important;
      border: 0 !important;
      white-space: nowrap !important;
    }

    .hidden {
      display: none !important;
    }

    /* =====================================================================
       Focus Visibility & Interactive Controls
       ===================================================================== */
    button, input, select {
      font: inherit;
      color: inherit;
    }

    :is(button, select, input[type="text"], input[type="number"]):focus-visible {
      outline: 2px solid var(--border-focus);
      outline-offset: 2px;
    }

    /* =====================================================================
       Modern Brand-Consistent Range Sliders (WebKit + Firefox separate rules)
       ===================================================================== */
    input[type="range"] {
      --slider-track-size: 0.42rem;
      --slider-thumb-size: 1.05rem;
      --slider-track-radius: 999px;
      --slider-thumb-radius: 50%;
      --slider-track-color: #4f6382;
      --slider-fill-color: var(--accent-cyan);
      --slider-thumb-color: #f8fafc;
      --slider-direction: to right;

      --attr-min: attr(min type(<number>), 0);
      --attr-max: attr(max type(<number>), 100);
      --control-value: attr(value type(<number>), 50);
      --slider-progress: calc(
        progress(var(--control-value), var(--attr-min), var(--attr-max)) * 100%
      );

      accent-color: var(--slider-fill-color);
      appearance: none;
      -webkit-appearance: none;
      inline-size: 100%;
      block-size: 2rem;
      margin: 0;
      padding: 0;
      border: 0;
      border-radius: 0;
      background: transparent;
      cursor: pointer;
    }

    @supports not (opacity: progress(1, 0, 100)) {
      input[type="range"] {
        --slider-progress: calc(
          (var(--control-value) - var(--attr-min)) /
          (var(--attr-max) - var(--attr-min)) * 100%
        );
      }
    }

    input[type="range"]:dir(rtl) {
      --slider-direction: to left;
    }

    input[type="range"].amber-slider {
      --slider-fill-color: var(--accent-amber);
    }

    /* WebKit / Blink track & thumb */
    input[type="range"]::-webkit-slider-runnable-track {
      block-size: var(--slider-track-size);
      border: 0;
      border-radius: var(--slider-track-radius);
      background: linear-gradient(
        var(--slider-direction),
        var(--slider-fill-color) var(--slider-progress),
        var(--slider-track-color) var(--slider-progress)
      );
    }

    input[type="range"].bipolar::-webkit-slider-runnable-track {
      background: linear-gradient(
        var(--slider-direction),
        var(--slider-track-color) 0%,
        var(--slider-track-color) min(50%, var(--slider-progress)),
        var(--slider-fill-color) min(50%, var(--slider-progress)),
        var(--slider-fill-color) max(50%, var(--slider-progress)),
        var(--slider-track-color) max(50%, var(--slider-progress)),
        var(--slider-track-color) 100%
      );
    }

    input[type="range"]::-webkit-slider-thumb {
      -webkit-appearance: none;
      appearance: none;
      inline-size: var(--slider-thumb-size);
      block-size: var(--slider-thumb-size);
      margin-block-start: calc((var(--slider-track-size) - var(--slider-thumb-size)) / 2);
      border: 2px solid var(--slider-fill-color);
      border-radius: var(--slider-thumb-radius);
      background: var(--slider-thumb-color);
      box-shadow: 0 1px 6px rgba(0, 0, 0, 0.55);
      transition: transform 0.1s ease, box-shadow 0.1s ease;
    }

    input[type="range"]:hover::-webkit-slider-thumb {
      transform: scale(1.1);
      box-shadow: 0 0 0 4px rgba(34, 211, 238, 0.2), 0 2px 8px rgba(0, 0, 0, 0.6);
    }

    /* Firefox track, progress & thumb (strictly separate rule blocks) */
    input[type="range"]::-moz-range-track {
      block-size: var(--slider-track-size);
      border: 0;
      border-radius: var(--slider-track-radius);
      background: var(--slider-track-color);
    }

    input[type="range"].bipolar::-moz-range-track {
      background: linear-gradient(
        var(--slider-direction),
        var(--slider-track-color) 0%,
        var(--slider-track-color) min(50%, var(--slider-progress)),
        var(--slider-fill-color) min(50%, var(--slider-progress)),
        var(--slider-fill-color) max(50%, var(--slider-progress)),
        var(--slider-track-color) max(50%, var(--slider-progress)),
        var(--slider-track-color) 100%
      );
    }

    input[type="range"]::-moz-range-progress {
      block-size: var(--slider-track-size);
      border-radius: var(--slider-track-radius);
      background: var(--slider-fill-color);
    }

    input[type="range"].bipolar::-moz-range-progress {
      background: transparent;
    }

    input[type="range"]::-moz-range-thumb {
      inline-size: var(--slider-thumb-size);
      block-size: var(--slider-thumb-size);
      border: 2px solid var(--slider-fill-color);
      border-radius: var(--slider-thumb-radius);
      background: var(--slider-thumb-color);
      box-shadow: 0 1px 6px rgba(0, 0, 0, 0.55);
      transition: transform 0.1s ease;
    }

    input[type="range"]:focus-visible {
      outline: 2px solid var(--slider-fill-color);
      outline-offset: 4px;
      border-radius: var(--radius-sm);
    }

    /* =====================================================================
       Accessible Native Switch + Feature-Detected Inline Fallback
       ===================================================================== */
    .switch-label {
      display: inline-flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      padding: 8px 12px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      cursor: pointer;
      user-select: none;
      transition: border-color 0.15s ease, background 0.15s ease;
    }

    .switch-label:hover {
      border-color: var(--border-strong);
      background: #121a29;
    }

    .switch-meta {
      display: flex;
      flex-direction: column;
      gap: 1px;
    }

    .switch-title {
      font-size: 13px;
      font-weight: 600;
      color: var(--text-primary);
    }

    .switch-sub {
      font-size: 11px;
      color: var(--text-muted);
    }

    input[type="checkbox"][switch] {
      accent-color: var(--accent-cyan);
      margin: 0;
      cursor: pointer;
      flex-shrink: 0;
    }

    input[type="checkbox"][switch].amber-switch {
      accent-color: var(--accent-amber);
    }

    input[type="checkbox"][switch]:focus-visible {
      outline: 2px solid var(--border-focus);
      outline-offset: 4px;
    }

    /* Applied ONLY when 'switch' in HTMLInputElement.prototype is false */
    input[type="checkbox"][switch].switch-fallback {
      -webkit-appearance: none;
      appearance: none;
      position: relative;
      width: 40px;
      height: 22px;
      border-radius: 999px;
      background: #33455f;
      border: 1px solid #526785;
      transition: background 0.16s ease, border-color 0.16s ease;
    }

    input[type="checkbox"][switch].switch-fallback::before {
      content: "";
      position: absolute;
      top: 2px;
      left: 2px;
      width: 16px;
      height: 16px;
      border-radius: 50%;
      background: #e2e8f0;
      box-shadow: 0 1px 3px rgba(0, 0, 0, 0.5);
      transition: transform 0.16s ease, background 0.16s ease;
    }

    input[type="checkbox"][switch].switch-fallback:checked {
      background: var(--accent-cyan);
      border-color: var(--accent-cyan);
    }

    input[type="checkbox"][switch].switch-fallback.amber-switch:checked {
      background: var(--accent-amber);
      border-color: var(--accent-amber);
    }

    input[type="checkbox"][switch].switch-fallback:checked::before {
      transform: translateX(18px);
      background: #0b0f17;
    }

    /* =====================================================================
       Layout Shell & Header Deck
       ===================================================================== */
    .app-shell {
      max-width: 1420px;
      margin: 0 auto;
      padding: 14px 18px 36px;
      display: flex;
      flex-direction: column;
      gap: 16px;
    }

    .topbar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 12px 16px;
      padding: 12px 16px;
      background: var(--bg-card);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-lg);
      box-shadow: var(--shadow-card);
    }

    .brand-group {
      display: flex;
      align-items: center;
      gap: 12px;
      min-width: 0;
    }

    .brand-logo {
      width: 36px;
      height: 36px;
      border-radius: 10px;
      background: linear-gradient(145deg, #132338, #0c1422);
      border: 1px solid rgba(34, 211, 238, 0.35);
      display: grid;
      place-items: center;
      flex-shrink: 0;
      box-shadow: 0 0 18px rgba(34, 211, 238, 0.15);
    }

    .brand-text {
      display: flex;
      flex-direction: column;
      gap: 2px;
    }

    .brand-title-row {
      display: flex;
      align-items: center;
      gap: 8px;
    }

    .brand-name {
      font-size: 16px;
      font-weight: 700;
      letter-spacing: 0.02em;
      color: var(--text-primary);
    }

    .hw-tag {
      font-size: 10px;
      font-weight: 600;
      letter-spacing: 0.06em;
      text-transform: uppercase;
      padding: 2px 6px;
      border-radius: 4px;
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      color: var(--accent-cyan);
    }

    .identity-row {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px;
    }

    .device-name-input {
      background: transparent;
      border: 1px solid transparent;
      border-radius: var(--radius-sm);
      padding: 1px 6px;
      margin-left: -6px;
      font-size: 12px;
      color: var(--text-secondary);
      width: 190px;
      transition: background 0.15s ease, border-color 0.15s ease, color 0.15s ease;
    }

    .device-name-input:hover {
      background: var(--bg-well);
      border-color: var(--border-subtle);
    }

    .device-name-input:focus {
      background: var(--bg-well);
      border-color: var(--accent-cyan);
      color: var(--text-primary);
    }

    .ip-badge {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 4px 9px;
      border-radius: 999px;
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      color: var(--text-secondary);
      font-size: 12px;
      cursor: pointer;
      transition: border-color 0.15s ease, color 0.15s ease, background 0.15s ease;
    }

    .ip-badge:hover {
      border-color: var(--accent-cyan);
      color: var(--text-primary);
      background: #111c2d;
    }

    .status-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: var(--accent-green);
      box-shadow: 0 0 8px rgba(16, 185, 129, 0.7);
      flex-shrink: 0;
    }

    .status-dot.offline {
      background: var(--accent-red);
      box-shadow: 0 0 8px rgba(239, 68, 68, 0.7);
    }

    /* Segmented Mode Toggle */
    .mode-switch {
      display: inline-grid;
      grid-template-columns: 1fr 1fr;
      padding: 3px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      gap: 3px;
    }

    .mode-btn {
      border: 0;
      background: transparent;
      color: var(--text-secondary);
      padding: 7px 16px;
      border-radius: 7px;
      font-size: 12px;
      font-weight: 700;
      letter-spacing: 0.08em;
      text-transform: uppercase;
      cursor: pointer;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      transition: background 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
    }

    .mode-btn:hover:not(.active) {
      color: var(--text-primary);
      background: rgba(255, 255, 255, 0.04);
    }

    .mode-btn.active[data-mode="follow"] {
      background: var(--accent-cyan-dim);
      color: var(--accent-cyan);
      box-shadow: inset 0 0 0 1px rgba(34, 211, 238, 0.45);
    }

    .mode-btn.active[data-mode="lead"] {
      background: var(--accent-amber-dim);
      color: var(--accent-amber);
      box-shadow: inset 0 0 0 1px rgba(245, 158, 11, 0.45);
    }

    /* Audio Output Device Picker */
    .output-picker {
      display: flex;
      align-items: center;
      gap: 8px;
      min-width: 240px;
      max-width: 380px;
      flex: 1 1 260px;
      justify-content: flex-end;
    }

    .output-picker-label {
      font-size: 11px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      color: var(--text-muted);
      white-space: nowrap;
    }

    .select-input, .text-input {
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-sm);
      padding: 7px 10px;
      color: var(--text-primary);
      font-size: 13px;
      min-width: 0;
      transition: border-color 0.15s ease, background 0.15s ease;
    }

    .select-input:hover, .text-input:hover {
      border-color: var(--border-strong);
    }

    .select-input:focus, .text-input:focus {
      border-color: var(--accent-cyan);
      background: #0c121d;
    }

    .output-select {
      width: 100%;
      max-width: 270px;
      text-overflow: ellipsis;
    }

    /* =====================================================================
       Buttons & Cards
       ===================================================================== */
    .btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      padding: 7px 13px;
      border-radius: var(--radius-sm);
      border: 1px solid var(--border-strong);
      background: var(--bg-elevated);
      color: var(--text-primary);
      font-size: 13px;
      font-weight: 600;
      cursor: pointer;
      white-space: nowrap;
      transition: background 0.14s ease, border-color 0.14s ease, transform 0.08s ease, box-shadow 0.14s ease;
    }

    .btn:hover:not(:disabled) {
      background: var(--bg-hover);
      border-color: #4b658d;
    }

    .btn:active:not(:disabled) {
      transform: translateY(1px);
    }

    .btn:disabled {
      opacity: 0.45;
      cursor: not-allowed;
    }

    .btn-primary {
      background: linear-gradient(180deg, #22d3ee, #0891b2);
      border-color: #38e1fa;
      color: #05131c;
      font-weight: 700;
    }

    .btn-primary:hover:not(:disabled) {
      background: linear-gradient(180deg, #4be0f6, #0aa4c8);
      border-color: #67e8f9;
      box-shadow: 0 0 16px rgba(34, 211, 238, 0.25);
    }

    .btn-amber {
      background: var(--accent-amber-dim);
      border-color: rgba(245, 158, 11, 0.5);
      color: #fbbf24;
    }

    .btn-amber:hover:not(:disabled) {
      background: rgba(245, 158, 11, 0.26);
      border-color: var(--accent-amber);
    }

    .btn-danger {
      background: var(--accent-red-dim);
      border-color: rgba(239, 68, 68, 0.45);
      color: #fca5a5;
    }

    .btn-danger:hover:not(:disabled) {
      background: rgba(239, 68, 68, 0.26);
      border-color: var(--accent-red);
    }

    .btn-ghost {
      background: var(--bg-well);
      border-color: var(--border-subtle);
      color: var(--text-secondary);
    }

    .btn-ghost:hover:not(:disabled) {
      color: var(--text-primary);
      border-color: var(--border-strong);
      background: var(--bg-elevated);
    }

    .btn-icon {
      padding: 7px 9px;
    }

    .btn-xs {
      padding: 4px 8px;
      font-size: 11px;
      border-radius: 5px;
    }

    .btn.active-pill {
      background: var(--accent-cyan-dim);
      border-color: var(--accent-cyan);
      color: var(--accent-cyan);
      box-shadow: 0 0 12px rgba(34, 211, 238, 0.14);
    }

    .btn.active-amber {
      background: var(--accent-amber-dim);
      border-color: var(--accent-amber);
      color: #fbbf24;
      box-shadow: 0 0 12px rgba(245, 158, 11, 0.16);
    }

    .card {
      background: var(--bg-card);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-lg);
      box-shadow: var(--shadow-card);
      padding: 16px;
      display: flex;
      flex-direction: column;
      gap: 14px;
    }

    .card-header {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px 12px;
    }

    .section-title {
      margin: 0;
      font-size: 12px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.09em;
      color: var(--text-secondary);
      display: inline-flex;
      align-items: center;
      gap: 7px;
    }

    .section-title::before {
      content: "";
      width: 3px;
      height: 12px;
      border-radius: 999px;
      background: var(--accent-cyan);
    }

    .section-title.amber::before {
      background: var(--accent-amber);
    }

    /* Badges */
    .badge {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 3px 8px;
      border-radius: 999px;
      font-size: 11px;
      font-weight: 700;
      letter-spacing: 0.04em;
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      color: var(--text-secondary);
    }

    .badge.cyan {
      background: var(--accent-cyan-dim);
      border-color: rgba(34, 211, 238, 0.45);
      color: var(--accent-cyan);
    }

    .badge.amber {
      background: var(--accent-amber-dim);
      border-color: rgba(245, 158, 11, 0.45);
      color: #fbbf24;
    }

    .badge.green {
      background: var(--accent-green-dim);
      border-color: rgba(16, 185, 129, 0.45);
      color: #34d399;
    }

    .badge.red {
      background: var(--accent-red-dim);
      border-color: rgba(239, 68, 68, 0.45);
      color: #fca5a5;
    }

    /* =====================================================================
       LED-Style Stereo VU Meters
       ===================================================================== */
    .vu-stack {
      display: flex;
      flex-direction: column;
      gap: 4px;
      width: 100%;
    }

    .vu-row {
      display: grid;
      grid-template-columns: 14px 1fr 44px;
      align-items: center;
      gap: 6px;
    }

    .vu-row.compact {
      grid-template-columns: 12px 1fr;
    }

    .vu-ch {
      font-size: 10px;
      font-weight: 700;
      color: var(--text-muted);
      text-align: center;
    }

    .vu-track {
      position: relative;
      height: 8px;
      border-radius: 3px;
      background: #090d14;
      border: 1px solid #1e2a3d;
      overflow: hidden;
    }

    .vu-row.compact .vu-track {
      height: 6px;
    }

    .vu-fill {
      height: 100%;
      width: 0%;
      background: linear-gradient(
        to right,
        #10b981 0%,
        #22d3ee 58%,
        #f59e0b 84%,
        #ef4444 97%
      );
      transition: width 90ms linear;
      position: relative;
    }

    /* Segmented LED grille overlay */
    .vu-track::after {
      content: "";
      position: absolute;
      inset: 0;
      background: repeating-linear-gradient(
        to right,
        transparent 0px,
        transparent 5px,
        rgba(11, 15, 23, 0.65) 5px,
        rgba(11, 15, 23, 0.65) 7px
      );
      pointer-events: none;
    }

    .vu-db {
      font-size: 10px;
      color: var(--text-muted);
      text-align: right;
    }

    /* =====================================================================
       FOLLOW VIEW
       ===================================================================== */
    .view-stack {
      display: flex;
      flex-direction: column;
      gap: 16px;
    }

    .follow-grid {
      display: grid;
      grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr);
      gap: 16px;
    }

    .leader-list {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .leader-item {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      padding: 10px 12px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
    }

    .leader-item.connected-item {
      border-color: rgba(16, 185, 129, 0.55);
      background: rgba(16, 185, 129, 0.06);
    }

    .leader-info {
      display: flex;
      flex-direction: column;
      gap: 2px;
      min-width: 0;
    }

    .leader-name {
      font-weight: 600;
      color: var(--text-primary);
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .leader-meta {
      font-size: 12px;
      color: var(--text-muted);
    }

    .empty-well {
      padding: 16px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px dashed var(--border-subtle);
      color: var(--text-muted);
      font-size: 12.5px;
      text-align: center;
    }

    .manual-connect-form {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      align-items: center;
      padding-top: 4px;
      border-top: 1px solid var(--border-subtle);
    }

    .manual-connect-form .ip-input {
      flex: 1 1 160px;
    }

    .manual-connect-form .port-input {
      width: 82px;
    }

    .telemetry-strip {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
      gap: 10px;
    }

    .metric-box {
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-md);
      padding: 10px 12px;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }

    .metric-label {
      font-size: 10.5px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.07em;
      color: var(--text-muted);
    }

    .metric-value {
      font-size: 18px;
      font-weight: 700;
      color: var(--text-primary);
    }

    .metric-sub {
      font-size: 11px;
      color: var(--text-muted);
    }

    .dsp-summary-pills {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }

    .spec-pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 6px 10px;
      border-radius: var(--radius-sm);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      font-size: 12px;
    }

    .spec-pill-key {
      color: var(--text-muted);
      font-size: 11px;
      text-transform: uppercase;
      letter-spacing: 0.05em;
    }

    .spec-pill-val {
      color: var(--text-primary);
      font-weight: 700;
    }

    /* Follow Read-Only 10-Band EQ Bar Visualizer */
    .ro-eq-grid {
      display: grid;
      grid-template-columns: repeat(10, minmax(0, 1fr));
      gap: 8px;
      padding: 12px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
    }

    .ro-eq-col {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 6px;
    }

    .ro-eq-val {
      font-size: 11px;
      font-weight: 600;
      color: var(--text-secondary);
    }

    .ro-eq-bar-well {
      position: relative;
      width: 14px;
      height: 110px;
      border-radius: 999px;
      background: #172133;
      border: 1px solid #26354f;
      overflow: hidden;
    }

    .ro-eq-zero {
      position: absolute;
      left: 0;
      right: 0;
      top: 50%;
      height: 1px;
      background: #52688a;
    }

    .ro-eq-fill {
      position: absolute;
      left: 1px;
      right: 1px;
      border-radius: 999px;
      transition: top 0.14s ease, height 0.14s ease, background 0.14s ease;
    }

    .ro-eq-freq {
      font-size: 10.5px;
      color: var(--text-muted);
    }

    /* =====================================================================
       LEAD VIEW: Transport & Source Bar
       ===================================================================== */
    .transport-bar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 12px 14px;
    }

    .play-btn {
      min-width: 132px;
      padding: 11px 18px;
      border-radius: var(--radius-md);
      border: 1px solid rgba(34, 211, 238, 0.55);
      background: linear-gradient(180deg, #163042, #0f2030);
      color: var(--accent-cyan);
      font-size: 14px;
      font-weight: 700;
      letter-spacing: 0.04em;
      cursor: pointer;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 8px;
      transition: all 0.15s ease;
    }

    .play-btn:hover {
      background: linear-gradient(180deg, #1c3f56, #13293d);
      box-shadow: 0 0 20px rgba(34, 211, 238, 0.22);
    }

    .play-btn.playing {
      background: linear-gradient(180deg, #10b981, #059669);
      border-color: #34d399;
      color: #031912;
      box-shadow: 0 0 22px rgba(16, 185, 129, 0.35);
    }

    .source-controls {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      flex: 1 1 380px;
    }

    .file-form {
      display: flex;
      align-items: center;
      gap: 8px;
      flex: 1 1 280px;
      min-width: 220px;
    }

    .file-form .text-input {
      flex: 1 1 auto;
    }

    .now-playing-pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 5px 10px;
      border-radius: var(--radius-sm);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      font-size: 12px;
      color: var(--text-secondary);
      max-width: 100%;
    }

    .now-playing-label {
      color: var(--text-primary);
      font-weight: 600;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      max-width: 280px;
    }

    /* =====================================================================
       LEAD VIEW: Room Presets Deck
       ===================================================================== */
    .presets-grid {
      display: grid;
      grid-template-columns: minmax(290px, 1.55fr) repeat(3, minmax(150px, 1fr));
      gap: 10px;
    }

    .preset-card {
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-md);
      padding: 11px 12px;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      gap: 10px;
      transition: border-color 0.15s ease, background 0.15s ease, box-shadow 0.15s ease;
    }

    .preset-card.active {
      border-color: var(--accent-cyan);
      background: rgba(34, 211, 238, 0.08);
      box-shadow: 0 0 0 1px rgba(34, 211, 238, 0.25);
    }

    .preset-card.active-21 {
      border-color: var(--accent-amber);
      background: rgba(245, 158, 11, 0.08);
      box-shadow: 0 0 0 1px rgba(245, 158, 11, 0.25);
    }

    .preset-trigger {
      text-align: left;
      background: transparent;
      border: 0;
      padding: 0;
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 3px;
      width: 100%;
    }

    .preset-title {
      font-size: 13px;
      font-weight: 700;
      color: var(--text-primary);
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 6px;
    }

    .preset-desc {
      font-size: 11.5px;
      color: var(--text-muted);
      line-height: 1.35;
    }

    .preset-21-controls {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding-top: 8px;
      border-top: 1px solid var(--border-subtle);
    }

    .preset-21-row {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .woofer-lp-box {
      display: flex;
      flex-direction: column;
      gap: 2px;
      flex: 1 1 170px;
    }

    .woofer-lp-header {
      display: flex;
      justify-content: space-between;
      align-items: center;
      font-size: 11px;
      color: var(--text-secondary);
    }

    .custom-presets-bar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      padding-top: 10px;
      border-top: 1px solid var(--border-subtle);
    }

    .custom-chips {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
      flex: 1 1 260px;
    }

    .preset-chip {
      display: inline-flex;
      align-items: center;
      border-radius: 999px;
      background: var(--bg-well);
      border: 1px solid var(--border-strong);
      overflow: hidden;
    }

    .preset-chip.active {
      border-color: var(--accent-cyan);
      background: var(--accent-cyan-dim);
    }

    .preset-chip-apply {
      border: 0;
      background: transparent;
      padding: 4px 10px;
      font-size: 12px;
      font-weight: 600;
      color: var(--text-primary);
      cursor: pointer;
    }

    .preset-chip-apply:hover {
      color: var(--accent-cyan);
    }

    .preset-chip-del {
      border: 0;
      border-left: 1px solid var(--border-subtle);
      background: transparent;
      padding: 4px 8px;
      font-size: 12px;
      color: var(--text-muted);
      cursor: pointer;
    }

    .preset-chip-del:hover {
      background: var(--accent-red-dim);
      color: #fca5a5;
    }

    .save-preset-form {
      display: flex;
      align-items: center;
      gap: 6px;
    }

    .save-preset-form .text-input {
      width: 175px;
      padding: 5px 9px;
      font-size: 12px;
    }

    /* =====================================================================
       LEAD VIEW: Speaker Control Deck (Roster + Inspector)
       ===================================================================== */
    .speaker-deck {
      display: grid;
      grid-template-columns: 330px minmax(0, 1fr);
      gap: 16px;
      align-items: start;
    }

    .node-list {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .node-card {
      width: 100%;
      text-align: left;
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      border-radius: var(--radius-md);
      padding: 12px;
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 9px;
      transition: border-color 0.14s ease, background 0.14s ease, box-shadow 0.14s ease;
    }

    .node-card:hover {
      border-color: var(--border-strong);
      background: #111928;
    }

    .node-card.selected {
      border-color: var(--accent-cyan);
      background: linear-gradient(180deg, rgba(34, 211, 238, 0.11), rgba(14, 20, 31, 0.96));
      box-shadow: 0 0 0 1px rgba(34, 211, 238, 0.28), 0 8px 18px rgba(0, 0, 0, 0.3);
    }

    .node-top {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 8px;
    }

    .node-name-wrap {
      display: flex;
      align-items: center;
      gap: 8px;
      min-width: 0;
    }

    .platform-icon {
      width: 28px;
      height: 28px;
      border-radius: 7px;
      background: var(--bg-elevated);
      border: 1px solid var(--border-subtle);
      display: grid;
      place-items: center;
      flex-shrink: 0;
      color: var(--accent-cyan);
    }

    .platform-icon.android {
      color: #34d399;
    }

    .node-title-block {
      min-width: 0;
    }

    .node-name {
      font-size: 13.5px;
      font-weight: 700;
      color: var(--text-primary);
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .node-ip {
      font-size: 11px;
      color: var(--text-muted);
    }

    .node-badges {
      display: flex;
      flex-wrap: wrap;
      gap: 5px;
      align-items: center;
    }

    /* Inspector Panel */
    .inspector-section {
      display: flex;
      flex-direction: column;
      gap: 10px;
      padding: 12px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
    }

    .inspector-subhead {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .subhead-label {
      font-size: 11px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: var(--text-muted);
    }

    .role-pills {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    .inspector-two-col {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 12px;
    }

    .slider-field {
      display: flex;
      flex-direction: column;
      gap: 4px;
      padding: 10px 12px;
      border-radius: var(--radius-md);
      background: var(--bg-well);
      border: 1px solid var(--border-subtle);
      transition: border-color 0.15s ease, box-shadow 0.15s ease;
    }

    .slider-field.highlighted {
      border-color: rgba(34, 211, 238, 0.55);
      box-shadow: 0 0 16px rgba(34, 211, 238, 0.1);
    }

    .slider-field.dimmed {
      opacity: 0.68;
    }

    .slider-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .slider-label {
      font-size: 12px;
      font-weight: 600;
      color: var(--text-secondary);
    }

    .slider-val {
      font-size: 13px;
      font-weight: 700;
      color: var(--accent-cyan);
    }

    .slider-val.amber {
      color: #fbbf24;
    }

    .nudge-row, .preset-pills-row {
      display: flex;
      flex-wrap: wrap;
      gap: 5px;
      margin-top: 2px;
    }

    .switches-grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 10px;
    }

    /* Live DSP Frequency Curve SVG */
    .dsp-graph-wrap {
      width: 100%;
      border-radius: var(--radius-sm);
      background: #080c13;
      border: 1px solid #1d293c;
      overflow: hidden;
      padding: 4px 6px 2px;
    }

    .dsp-graph-svg {
      display: block;
      width: 100%;
      height: 104px;
    }

    /* 10-Band Interactive Graphic EQ */
    .eq-grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 6px 16px;
    }

    .eq-band-row {
      display: grid;
      grid-template-columns: 44px 1fr 52px;
      align-items: center;
      gap: 8px;
    }

    .eq-freq-label {
      font-size: 11.5px;
      font-weight: 600;
      color: var(--text-secondary);
      text-align: right;
    }

    .eq-db-out {
      font-size: 11.5px;
      font-weight: 700;
      text-align: right;
      color: var(--text-secondary);
    }

    .eq-db-out.pos {
      color: var(--accent-cyan);
    }

    .eq-db-out.neg {
      color: var(--accent-amber);
    }

    /* Toast Notifications */
    .toast-region {
      position: fixed;
      right: 18px;
      bottom: 18px;
      z-index: 1000;
      display: flex;
      flex-direction: column;
      gap: 8px;
      max-width: 360px;
      pointer-events: none;
    }

    .toast {
      pointer-events: auto;
      padding: 10px 14px;
      border-radius: var(--radius-md);
      background: #172133;
      border: 1px solid var(--border-strong);
      color: var(--text-primary);
      font-size: 12.5px;
      box-shadow: 0 10px 28px rgba(0, 0, 0, 0.5);
      display: flex;
      align-items: center;
      gap: 8px;
      animation: toast-in 0.16s ease-out;
    }

    .toast.error {
      border-color: rgba(239, 68, 68, 0.65);
      background: #27131a;
      color: #fecaca;
    }

    .toast.success {
      border-color: rgba(16, 185, 129, 0.55);
    }

    @keyframes toast-in {
      from { opacity: 0; transform: translateY(8px); }
      to { opacity: 1; transform: translateY(0); }
    }

    .spin {
      animation: spin 0.7s linear infinite;
    }

    @keyframes spin {
      to { transform: rotate(360deg); }
    }

    /* =====================================================================
       Responsive Breakpoints
       ===================================================================== */
    @media (max-width: 1100px) {
      .presets-grid {
        grid-template-columns: repeat(2, minmax(0, 1fr));
      }
      .speaker-deck {
        grid-template-columns: 280px minmax(0, 1fr);
      }
    }

    @media (max-width: 880px) {
      .follow-grid,
      .speaker-deck,
      .inspector-two-col,
      .eq-grid {
        grid-template-columns: 1fr;
      }
      .ro-eq-grid {
        gap: 4px;
        padding: 10px 6px;
      }
    }

    @media (max-width: 620px) {
      .app-shell {
        padding: 10px 10px 28px;
      }
      .presets-grid,
      .switches-grid {
        grid-template-columns: 1fr;
      }
      .output-picker {
        justify-content: stretch;
        max-width: none;
      }
      .output-select {
        max-width: none;
      }
    }
  </style>
</head>
<body>
  <div class="app-shell">
    <!-- ===================================================================
         HEADER DECK
         =================================================================== -->
    <header class="topbar">
      <div class="brand-group">
        <div class="brand-logo" aria-hidden="true">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
            <path d="M2 13h3.2l2.3-7 3.5 12 3.3-9 2.5 4H22" stroke="#22d3ee" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>
          </svg>
        </div>
        <div class="brand-text">
          <div class="brand-title-row">
            <span class="brand-name">SyncMesh</span>
            <span class="hw-tag mono">SM01 · 48kHz</span>
            <span id="backend-status-dot" class="status-dot" title="Connected to local SyncMesh engine"></span>
          </div>
          <div class="identity-row">
            <label for="device-name-input" class="sr-only">This device name</label>
            <input
              id="device-name-input"
              class="device-name-input"
              type="text"
              maxlength="48"
              placeholder="PC Speaker Name"
              title="Click to rename this SyncMesh node"
            >
            <button
              id="local-ip-btn"
              type="button"
              class="ip-badge mono"
              title="Click to copy local IP address"
            >
              <span aria-hidden="true">LAN</span>
              <span id="local-ip-text">127.0.0.1</span>
            </button>
          </div>
        </div>
      </div>

      <nav class="mode-switch" aria-label="Operating mode" role="radiogroup">
        <button
          id="mode-follow-btn"
          type="button"
          class="mode-btn active"
          data-mode="follow"
          role="radio"
          aria-checked="true"
        >
          Follow
        </button>
        <button
          id="mode-lead-btn"
          type="button"
          class="mode-btn"
          data-mode="lead"
          role="radio"
          aria-checked="false"
        >
          Lead
        </button>
      </nav>

      <div class="output-picker">
        <label for="output-device-select" class="output-picker-label">Output</label>
        <select id="output-device-select" class="select-input output-select" aria-label="Audio output device">
          <option value="">System Default</option>
        </select>
        <button
          id="refresh-devices-btn"
          type="button"
          class="btn btn-ghost btn-icon"
          title="Refresh Windows audio output devices (Bluetooth / USB / Speakers)"
          aria-label="Refresh audio output devices"
        >
          <svg id="refresh-devices-icon" width="15" height="15" viewBox="0 0 24 24" fill="none" aria-hidden="true">
            <path d="M21 12a9 9 0 1 1-2.64-6.36M21 3v6h-6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>
          </svg>
        </button>
      </div>
    </header>

    <!-- ===================================================================
         FOLLOW VIEW
         =================================================================== -->
    <main id="follow-view" class="view-stack">
      <div class="follow-grid">
        <!-- Leader Discovery & Manual Connect -->
        <section class="card" aria-labelledby="follow-connect-heading">
          <div class="card-header">
            <h2 id="follow-connect-heading" class="section-title">Leader Discovery &amp; Connection</h2>
            <span id="follow-conn-badge" class="badge">Disconnected</span>
          </div>

          <div id="discovered-leaders-list" class="leader-list">
            <div class="empty-well">Listening for SyncMesh Leader beacons on UDP 47470…</div>
          </div>

          <form id="manual-connect-form" class="manual-connect-form" autocomplete="off">
            <label for="manual-ip-input" class="sr-only">Manual Leader IP</label>
            <input
              id="manual-ip-input"
              class="text-input ip-input mono"
              type="text"
              placeholder="Leader IP (e.g. 192.168.43.1)"
              inputmode="decimal"
            >
            <label for="manual-port-input" class="sr-only">Leader TCP Port</label>
            <input
              id="manual-port-input"
              class="text-input port-input mono"
              type="number"
              min="1"
              max="65535"
              value="47471"
              title="Control TCP Port (default 47471)"
            >
            <button type="submit" class="btn btn-primary">Connect</button>
            <button id="follow-disconnect-btn" type="button" class="btn btn-danger" disabled>Disconnect</button>
          </form>
        </section>

        <!-- Live Sync Telemetry & Stereo VU -->
        <section class="card" aria-labelledby="follow-telemetry-heading">
          <div class="card-header">
            <h2 id="follow-telemetry-heading" class="section-title">Live Sync Telemetry</h2>
            <span id="follow-play-badge" class="badge">Standby</span>
          </div>

          <div class="telemetry-strip">
            <div class="metric-box">
              <span class="metric-label">NTP Offset</span>
              <span id="tel-offset" class="metric-value mono">-- ms</span>
              <span id="tel-clock-state" class="metric-sub">Unsynced</span>
            </div>
            <div class="metric-box">
              <span class="metric-label">Network RTT</span>
              <span id="tel-rtt" class="metric-value mono">-- ms</span>
              <span class="metric-sub">Min-RTT filter</span>
            </div>
            <div class="metric-box">
              <span class="metric-label">Packets RX</span>
              <span id="tel-rx" class="metric-value mono">0</span>
              <span id="tel-played" class="metric-sub mono">Played: 0</span>
            </div>
            <div class="metric-box">
              <span class="metric-label">Jitter Health</span>
              <span id="tel-drops" class="metric-value mono">0 late</span>
              <span id="tel-gaps" class="metric-sub mono">Gaps: 0 · Q: 0</span>
            </div>
          </div>

          <div class="inspector-section">
            <div class="inspector-subhead">
              <span class="subhead-label">Output Level (Post-DSP Stereo)</span>
              <span id="follow-leader-label" class="mono" style="font-size:11.5px; color:var(--text-muted);">No leader</span>
            </div>
            <div class="vu-stack">
              <div class="vu-row">
                <span class="vu-ch mono">L</span>
                <div class="vu-track"><div id="follow-vu-l" class="vu-fill"></div></div>
                <span id="follow-db-l" class="vu-db mono">-∞ dB</span>
              </div>
              <div class="vu-row">
                <span class="vu-ch mono">R</span>
                <div class="vu-track"><div id="follow-vu-r" class="vu-fill"></div></div>
                <span id="follow-db-r" class="vu-db mono">-∞ dB</span>
              </div>
            </div>
          </div>
        </section>
      </div>

      <!-- Read-Only Live DSP Inspector (Synced from Leader) -->
      <section class="card" aria-labelledby="follow-dsp-heading">
        <div class="card-header">
          <h2 id="follow-dsp-heading" class="section-title">Active Node DSP (Synced From Leader)</h2>
          <span class="badge cyan">Read-Only Monitor</span>
        </div>

        <div class="dsp-summary-pills">
          <div class="spec-pill">
            <span class="spec-pill-key">Role</span>
            <span id="ro-role" class="spec-pill-val mono">STEREO</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Width</span>
            <span id="ro-width" class="spec-pill-val mono">1.00×</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Phase</span>
            <span id="ro-phase" class="spec-pill-val mono">0° NORM</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">High-Pass</span>
            <span id="ro-hp" class="spec-pill-val mono">OFF</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Low-Pass</span>
            <span id="ro-lp" class="spec-pill-val mono">OFF</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Delay</span>
            <span id="ro-delay" class="spec-pill-val mono">0 ms</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Volume</span>
            <span id="ro-vol" class="spec-pill-val mono">100%</span>
          </div>
          <div class="spec-pill">
            <span class="spec-pill-key">Limiter</span>
            <span id="ro-limiter" class="spec-pill-val mono">ON</span>
          </div>
        </div>

        <div class="dsp-graph-wrap">
          <svg id="follow-dsp-svg" class="dsp-graph-svg" viewBox="0 0 600 110" preserveAspectRatio="none" role="img" aria-label="Active frequency response curve"></svg>
        </div>

        <div id="ro-eq-grid" class="ro-eq-grid" aria-label="Active 10-band equalizer levels"></div>
      </section>
    </main>

    <!-- ===================================================================
         LEAD VIEW
         =================================================================== -->
    <main id="lead-view" class="view-stack hidden">
      <!-- Transport & Source Bar -->
      <section class="card" aria-labelledby="lead-transport-heading">
        <div class="card-header">
          <h2 id="lead-transport-heading" class="section-title amber">Master Transport &amp; Audio Source</h2>
          <div class="now-playing-pill">
            <span id="source-type-badge" class="badge cyan">TEST GROOVE</span>
            <span id="source-label-text" class="now-playing-label">Built-in Sync Test Groove</span>
          </div>
        </div>

        <div class="transport-bar">
          <button id="lead-play-btn" type="button" class="play-btn" aria-pressed="false">
            <svg id="lead-play-icon" width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M8 5v14l11-7z"/>
            </svg>
            <span id="lead-play-text">PLAY</span>
          </button>

          <div class="source-controls">
            <button id="source-test-btn" type="button" class="btn active-pill">
              Test Groove
            </button>

            <form id="source-file-form" class="file-form" autocomplete="off">
              <label for="source-file-input" class="sr-only">Local WAV or MP3 file path</label>
              <input
                id="source-file-input"
                class="text-input mono"
                type="text"
                placeholder="C:\Music\track.wav or .mp3"
              >
              <button type="submit" class="btn btn-primary">Load File</button>
            </form>
          </div>
        </div>
      </section>

      <!-- One-Tap Room Presets -->
      <section class="card" aria-labelledby="lead-presets-heading">
        <div class="card-header">
          <h2 id="lead-presets-heading" class="section-title amber">One-Tap Room Presets</h2>
          <span id="active-preset-badge" class="badge">Custom / Manual</span>
        </div>

        <div class="presets-grid">
          <!-- 2.1 Woofer + Bar Card -->
          <div id="preset-card-2_1_woofer_bar" class="preset-card">
            <button type="button" class="preset-trigger" data-preset="2_1_woofer_bar">
              <span class="preset-title">
                <span>2.1 Woofer + Bar</span>
                <span class="badge amber">BoomBest + NR-4017</span>
              </span>
              <span class="preset-desc">Subwoofer mono low-pass + wide soundbar high-pass crossover split.</span>
            </button>

            <div class="preset-21-controls">
              <div class="preset-21-row">
                <button id="swap-21-btn" type="button" class="btn btn-amber btn-xs">
                  Swap Bar ↔ Woofer
                </button>
                <span id="swap-21-state" class="mono" style="font-size:11px; color:var(--text-muted);">Standard roles</span>
              </div>
              <div class="woofer-lp-box">
                <div class="woofer-lp-header">
                  <label for="woofer-lp-slider">Woofer LP Cutoff</label>
                  <output id="woofer-lp-val" for="woofer-lp-slider" class="mono" style="color:#fbbf24; font-weight:700;">250 Hz</output>
                </div>
                <input
                  id="woofer-lp-slider"
                  class="amber-slider"
                  type="range"
                  min="80"
                  max="400"
                  step="5"
                  value="250"
                  aria-valuetext="250 Hz"
                >
              </div>
            </div>
          </div>

          <!-- True Stereo Pair -->
          <div id="preset-card-true_stereo" class="preset-card">
            <button type="button" class="preset-trigger" data-preset="true_stereo">
              <span class="preset-title">True Stereo Pair</span>
              <span class="preset-desc">Dedicated Left-Only and Right-Only separation across two speakers.</span>
            </button>
            <div class="preset-pills-row">
              <span class="badge">L / R Split</span>
              <span class="badge">Full Range</span>
            </div>
          </div>

          <!-- 360 Party Mode -->
          <div id="preset-card-party_360" class="preset-card">
            <button type="button" class="preset-trigger" data-preset="party_360">
              <span class="preset-title">360° Party Mode</span>
              <span class="preset-desc">Wide 1.50× spatial field with warm bass lift and airy highs on every node.</span>
            </button>
            <div class="preset-pills-row">
              <span class="badge cyan">WIDE_360</span>
              <span class="badge">All Nodes</span>
            </div>
          </div>

          <!-- Flat -->
          <div id="preset-card-flat" class="preset-card">
            <button type="button" class="preset-trigger" data-preset="flat">
              <span class="preset-title">Flat Reference</span>
              <span class="preset-desc">Neutral stereo passthrough, 0 dB EQ, crossovers bypassed, limiter on.</span>
            </button>
            <div class="preset-pills-row">
              <span class="badge">0 dB EQ</span>
              <span class="badge">Bypass X-Over</span>
            </div>
          </div>
        </div>

        <!-- Custom Presets Bar -->
        <div class="custom-presets-bar">
          <div id="custom-presets-list" class="custom-chips">
            <span style="font-size:12px; color:var(--text-muted);">No saved custom presets yet.</span>
          </div>
          <form id="save-preset-form" class="save-preset-form" autocomplete="off">
            <label for="save-preset-input" class="sr-only">New custom preset name</label>
            <input
              id="save-preset-input"
              class="text-input"
              type="text"
              maxlength="40"
              placeholder="Preset name…"
            >
            <button type="submit" class="btn btn-ghost">Save Current</button>
          </form>
        </div>
      </section>

      <!-- Speaker Control Deck -->
      <div class="speaker-deck">
        <!-- Speaker Roster -->
        <section class="card" aria-labelledby="lead-nodes-heading">
          <div class="card-header">
            <h2 id="lead-nodes-heading" class="section-title">Speakers</h2>
            <span id="node-count-badge" class="badge cyan mono">1 Node</span>
          </div>
          <div id="speaker-nodes-list" class="node-list">
            <div class="empty-well">Waiting for audio engine state…</div>
          </div>
        </section>

        <!-- Selected Speaker Inspector -->
        <section class="card" aria-labelledby="inspector-heading">
          <div class="card-header">
            <div>
              <h2 id="inspector-heading" class="section-title">Speaker DSP Inspector</h2>
              <div id="insp-node-subtitle" class="mono" style="font-size:12px; color:var(--text-muted); margin-top:3px;">
                Select a speaker to edit
              </div>
            </div>
            <div style="display:flex; align-items:center; gap:8px;">
              <span id="insp-node-badge" class="badge amber">Leader</span>
              <span id="insp-node-rtt" class="badge mono">Local</span>
            </div>
          </div>

          <!-- Selected Node Live VU -->
          <div class="inspector-section" style="padding:10px 12px;">
            <div class="vu-stack">
              <div class="vu-row">
                <span class="vu-ch mono">L</span>
                <div class="vu-track"><div id="insp-vu-l" class="vu-fill"></div></div>
                <span id="insp-db-l" class="vu-db mono">-∞ dB</span>
              </div>
              <div class="vu-row">
                <span class="vu-ch mono">R</span>
                <div class="vu-track"><div id="insp-vu-r" class="vu-fill"></div></div>
                <span id="insp-db-r" class="vu-db mono">-∞ dB</span>
              </div>
            </div>
          </div>

          <!-- Channel Role + Width + Switches -->
          <div class="inspector-section">
            <div class="inspector-subhead">
              <span class="subhead-label">Channel Routing Role</span>
              <span id="insp-role-hint" style="font-size:11.5px; color:var(--text-muted);">Standard L/R stereo</span>
            </div>
            <div id="role-pills" class="role-pills" role="group" aria-label="Channel role">
              <button type="button" class="btn btn-ghost btn-xs" data-role="STEREO">STEREO</button>
              <button type="button" class="btn btn-ghost btn-xs" data-role="LEFT_ONLY">LEFT_ONLY</button>
              <button type="button" class="btn btn-ghost btn-xs" data-role="RIGHT_ONLY">RIGHT_ONLY</button>
              <button type="button" class="btn btn-ghost btn-xs" data-role="MONO_SUM">MONO_SUM</button>
              <button type="button" class="btn btn-ghost btn-xs" data-role="WIDE_360">WIDE_360</button>
            </div>
          </div>

          <!-- Volume & Stereo Width -->
          <div class="inspector-two-col">
            <div class="slider-field">
              <div class="slider-head">
                <label for="insp-volume-slider" class="slider-label">Output Volume</label>
                <output id="insp-volume-val" for="insp-volume-slider" class="slider-val mono">100%</output>
              </div>
              <input
                id="insp-volume-slider"
                type="range"
                min="0"
                max="100"
                step="1"
                value="100"
                aria-valuetext="100 percent"
              >
            </div>

            <div id="width-field" class="slider-field">
              <div class="slider-head">
                <label for="insp-width-slider" class="slider-label">Stereo Width <span id="width-mode-note" style="font-weight:400; color:var(--text-muted);">(WIDE_360)</span></label>
                <output id="insp-width-val" for="insp-width-slider" class="slider-val mono">1.00×</output>
              </div>
              <input
                id="insp-width-slider"
                type="range"
                min="0"
                max="2"
                step="0.05"
                value="1.00"
                aria-valuetext="1.00x"
              >
            </div>
          </div>

          <!-- Sync Delay with Fine Nudge -->
          <div class="slider-field">
            <div class="slider-head">
              <label for="insp-delay-slider" class="slider-label">Bluetooth / Acoustic Sync Delay</label>
              <output id="insp-delay-val" for="insp-delay-slider" class="slider-val amber mono">0 ms</output>
            </div>
            <input
              id="insp-delay-slider"
              class="bipolar amber-slider"
              type="range"
              min="-300"
              max="300"
              step="1"
              value="0"
              aria-valuetext="0 ms"
            >
            <div class="nudge-row" role="group" aria-label="Fine delay nudge">
              <button type="button" class="btn btn-ghost btn-xs mono" data-delay-delta="-10">-10 ms</button>
              <button type="button" class="btn btn-ghost btn-xs mono" data-delay-delta="-1">-1 ms</button>
              <button type="button" class="btn btn-ghost btn-xs mono" data-delay-reset="0">0 ms</button>
              <button type="button" class="btn btn-ghost btn-xs mono" data-delay-delta="1">+1 ms</button>
              <button type="button" class="btn btn-ghost btn-xs mono" data-delay-delta="10">+10 ms</button>
            </div>
          </div>

          <!-- Switches: Phase Invert & Limiter -->
          <div class="switches-grid">
            <label class="switch-label" for="insp-phase-switch">
              <span class="switch-meta">
                <span class="switch-title">Phase Invert (180°)</span>
                <span class="switch-sub">Flip polarity for bass alignment</span>
              </span>
              <input id="insp-phase-switch" class="amber-switch" type="checkbox" switch>
            </label>

            <label class="switch-label" for="insp-limiter-switch">
              <span class="switch-meta">
                <span class="switch-title">Soft-Clip Limiter</span>
                <span class="switch-sub">Smooth tanh peak protection</span>
              </span>
              <input id="insp-limiter-switch" type="checkbox" switch checked>
            </label>
          </div>

          <!-- Crossover Filters: High-Pass & Low-Pass -->
          <div class="inspector-two-col">
            <div class="slider-field">
              <div class="slider-head">
                <label for="insp-hp-slider" class="slider-label">High-Pass Crossover (2nd-Order)</label>
                <output id="insp-hp-val" for="insp-hp-slider" class="slider-val mono">Off</output>
              </div>
              <input
                id="insp-hp-slider"
                type="range"
                min="0"
                max="1000"
                step="1"
                value="0"
                aria-valuetext="Off"
              >
              <div id="hp-presets" class="preset-pills-row">
                <button type="button" class="btn btn-ghost btn-xs mono" data-hp="0">Off</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-hp="40">40 Hz</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-hp="130">130 Hz</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-hp="250">250 Hz</button>
              </div>
            </div>

            <div class="slider-field">
              <div class="slider-head">
                <label for="insp-lp-slider" class="slider-label">Low-Pass Crossover (2nd-Order)</label>
                <output id="insp-lp-val" for="insp-lp-slider" class="slider-val amber mono">Off</output>
              </div>
              <input
                id="insp-lp-slider"
                class="amber-slider"
                type="range"
                min="0"
                max="1000"
                step="1"
                value="1000"
                aria-valuetext="Off"
              >
              <div id="lp-presets" class="preset-pills-row">
                <button type="button" class="btn btn-ghost btn-xs mono" data-lp="0">Off</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-lp="80">80 Hz</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-lp="130">130 Hz</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-lp="250">250 Hz</button>
                <button type="button" class="btn btn-ghost btn-xs mono" data-lp="400">400 Hz</button>
              </div>
            </div>
          </div>

          <!-- 10-Band Graphic EQ + Live Curve -->
          <div class="inspector-section">
            <div class="inspector-subhead">
              <span class="subhead-label">10-Band RBJ Graphic Equalizer (-12 to +12 dB)</span>
              <button id="eq-flat-btn" type="button" class="btn btn-ghost btn-xs">Flat EQ (0 dB)</button>
            </div>

            <div class="dsp-graph-wrap">
              <svg id="lead-dsp-svg" class="dsp-graph-svg" viewBox="0 0 600 110" preserveAspectRatio="none" role="img" aria-label="Selected speaker DSP response curve"></svg>
            </div>

            <div id="lead-eq-grid" class="eq-grid"></div>
          </div>
        </section>
      </div>
    </main>
  </div>

  <!-- Live Toast Feedback -->
  <div id="toast-region" class="toast-region" role="status" aria-live="polite" aria-atomic="true"></div>

  <script>
  (() => {
    "use strict";

    // =========================================================================
    // Constants & DSP Curve Reference
    // =========================================================================
    const EQ_BANDS_HZ = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
    const EQ_LABELS = ["31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"];
    const EQ_Q = 1.41;
    const SAMPLE_RATE = 48000;
    const ROLE_HINTS = {
      STEREO: "Standard L/R stereo",
      LEFT_ONLY: "Dedicated Left channel (mono L->L/R)",
      RIGHT_ONLY: "Dedicated Right channel (mono R->L/R)",
      MONO_SUM: "0.5(L+R) summed mono (ideal for subwoofers)",
      WIDE_360: "Mid/Side stereo widener (uses Width slider)"
    };

    // =========================================================================
    // Application State & Anti-Clobber Control Locks
    // =========================================================================
    let appState = null;
    let selectedNodeId = null;
    let lastDeviceSig = "";
    let lastDiscoveredSig = "";
    let lastCustomPresetsSig = "";
    let lastNodeIdsSig = "";
    let pollTimer = null;
    let pollInFlight = false;

    // Prevents 350ms background polls from clobbering active drags or in-flight edits
    const draggingControls = new Set();
    const controlHoldUntil = new Map();
    const HOLD_MS = 900;

    // Local optimistic working copy of the selected speaker's controls
    let localNodeDraft = null;

    // =========================================================================
    // Feature Detection: Native <input type="checkbox" switch> fallback
    // =========================================================================
    const supportsNativeSwitch = "switch" in HTMLInputElement.prototype;
    function initSwitches() {
      document.querySelectorAll('input[type="checkbox"][switch]').forEach((el) => {
        if (!supportsNativeSwitch) {
          el.classList.add("switch-fallback");
          el.setAttribute("role", "switch");
          el.setAttribute("aria-checked", String(el.checked));
          el.addEventListener("change", () => {
            el.setAttribute("aria-checked", String(el.checked));
          });
        }
      });
    }

    function setSwitchChecked(el, checked) {
      el.checked = Boolean(checked);
      if (!supportsNativeSwitch) {
        el.setAttribute("aria-checked", String(el.checked));
      }
    }

    // =========================================================================
    // Slider Progress Sync (Modern CSS progress() + fallback CSS vars)
    // =========================================================================
    function syncSliderVisual(slider) {
      slider.style.setProperty("--attr-min", slider.min === "" ? "0" : slider.min);
      slider.style.setProperty("--attr-max", slider.max === "" ? "100" : slider.max);
      slider.style.setProperty("--control-value", slider.value);
    }

    function markControlHold(key, ms = HOLD_MS) {
      controlHoldUntil.set(key, performance.now() + ms);
    }

    function isControlLocked(key) {
      if (draggingControls.has(key)) return true;
      const until = controlHoldUntil.get(key);
      return until !== undefined && performance.now() < until;
    }

    function clearInspectorHolds() {
      controlHoldUntil.clear();
      draggingControls.clear();
    }

    function bindDragLifecycle(el, lockKey) {
      const start = () => {
        draggingControls.add(lockKey);
        markControlHold(lockKey, HOLD_MS);
      };
      const end = () => {
        draggingControls.delete(lockKey);
        markControlHold(lockKey, HOLD_MS);
      };
      el.addEventListener("pointerdown", start);
      el.addEventListener("pointerup", end);
      el.addEventListener("pointercancel", end);
      el.addEventListener("blur", end);
      el.addEventListener("change", end);
    }

    // Leading + trailing throttle for smooth real-time DSP sweeps
    function createThrottledSender(fn, intervalMs = 70) {
      let timer = null;
      let lastSent = 0;
      let pendingArgs = null;

      function invoke(args) {
        lastSent = performance.now();
        pendingArgs = null;
        fn(...args);
      }

      const wrapped = (...args) => {
        const now = performance.now();
        const elapsed = now - lastSent;
        if (elapsed >= intervalMs && !timer) {
          invoke(args);
        } else {
          pendingArgs = args;
          if (!timer) {
            timer = setTimeout(() => {
              timer = null;
              if (pendingArgs) invoke(pendingArgs);
            }, Math.max(15, intervalMs - elapsed));
          }
        }
      };

      wrapped.flush = (...args) => {
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        invoke(args.length ? args : (pendingArgs || []));
      };

      return wrapped;
    }

    // =========================================================================
    // Logarithmic Crossover Mapping (Acoustically natural Hz scaling)
    // =========================================================================
    function hpSliderToHz(pos) {
      const p = Number(pos);
      if (p <= 0) return 0;
      const raw = 20 * Math.pow(1000 / 20, (p - 1) / 999);
      return raw <= 100 ? Math.round(raw) : Math.round(raw / 5) * 5;
    }

    function hpHzToSlider(hz) {
      const f = Number(hz) || 0;
      if (f <= 0) return 0;
      const clamped = Math.min(1000, Math.max(20, f));
      return Math.round(1 + 999 * (Math.log(clamped / 20) / Math.log(1000 / 20)));
    }

    function lpSliderToHz(pos) {
      const p = Number(pos);
      if (p >= 1000) return 0;
      const raw = 60 * Math.pow(8000 / 60, p / 999);
      if (raw < 300) return Math.round(raw / 5) * 5;
      if (raw < 1000) return Math.round(raw / 10) * 10;
      return Math.round(raw / 50) * 50;
    }

    function lpHzToSlider(hz) {
      const f = Number(hz) || 0;
      if (f <= 0) return 1000;
      const clamped = Math.min(8000, Math.max(60, f));
      return Math.round(999 * (Math.log(clamped / 60) / Math.log(8000 / 60)));
    }

    function formatHz(hz) {
      const f = Number(hz) || 0;
      if (f <= 0) return "Off";
      if (f >= 1000) {
        const khz = f / 1000;
        return Number.isInteger(khz) ? `${khz} kHz` : `${khz.toFixed(2).replace(/0$/, "")} kHz`;
      }
      return `${Math.round(f)} Hz`;
    }

    function formatSignedMs(ms) {
      const n = Math.round(Number(ms) || 0);
      return n > 0 ? `+${n} ms` : `${n} ms`;
    }

    function formatSignedDb(db) {
      const n = Number(db) || 0;
      if (Math.abs(n) < 0.05) return "0.0 dB";
      return `${n > 0 ? "+" : ""}${n.toFixed(1)} dB`;
    }

    function rmsToMeter(rms) {
      const v = Math.max(0, Math.min(1, Number(rms) || 0));
      if (v < 0.0005) return { pct: 0, dbText: "-∞ dB" };
      const db = 20 * Math.log10(v);
      const pct = Math.max(0, Math.min(100, ((db + 54) / 54) * 100));
      return { pct, dbText: `${db.toFixed(1)} dB` };
    }

    function updateVuBar(fillEl, dbEl, rms) {
      const { pct, dbText } = rmsToMeter(rms);
      fillEl.style.width = `${pct.toFixed(1)}%`;
      if (dbEl) dbEl.textContent = dbText;
    }

    // =========================================================================
    // Exact RBJ Biquad + Butterworth Frequency Response Curve (SVG)
    // =========================================================================
    function biquadMagSq(b0, b1, b2, a0, a1, a2, w) {
      const nb0 = b0 / a0, nb1 = b1 / a0, nb2 = b2 / a0;
      const na1 = a1 / a0, na2 = a2 / a0;
      const cw = Math.cos(w), sw = Math.sin(w);
      const c2 = Math.cos(2 * w), s2 = Math.sin(2 * w);
      const nr = nb0 + nb1 * cw + nb2 * c2;
      const ni = -nb1 * sw - nb2 * s2;
      const dr = 1 + na1 * cw + na2 * c2;
      const di = -na1 * sw - na2 * s2;
      return (nr * nr + ni * ni) / Math.max(1e-12, dr * dr + di * di);
    }

    function renderDspCurve(svgEl, dsp) {
      if (!svgEl) return;
      const cfg = dsp || {};
      const hp = Number(cfg.hp_hz) || 0;
      const lp = Number(cfg.lp_hz) || 0;
      const gains = Array.isArray(cfg.eq_gains_db) ? cfg.eq_gains_db : new Array(10).fill(0);

      // Precompute active biquads matching SPEC.md
      const sections = [];
      const qButter = Math.SQRT1_2;

      if (hp > 0) {
        const w0 = (2 * Math.PI * hp) / SAMPLE_RATE;
        const c = Math.cos(w0), s = Math.sin(w0), a = s / (2 * qButter);
        sections.push([(1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a]);
      }
      if (lp > 0) {
        const w0 = (2 * Math.PI * lp) / SAMPLE_RATE;
        const c = Math.cos(w0), s = Math.sin(w0), a = s / (2 * qButter);
        sections.push([(1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a]);
      }
      for (let i = 0; i < 10; i++) {
        const g = Number(gains[i]) || 0;
        if (Math.abs(g) < 0.01) continue;
        const w0 = (2 * Math.PI * EQ_BANDS_HZ[i]) / SAMPLE_RATE;
        const c = Math.cos(w0), s = Math.sin(w0);
        const A = Math.pow(10, g / 40);
        const a = s / (2 * EQ_Q);
        sections.push([1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A]);
      }

      const W = 600, H = 110;
      const padT = 8, padB = 18;
      const plotH = H - padT - padB;
      const fMin = 20, fMax = 20000;
      const logSpan = Math.log(fMax / fMin);
      const dbToY = (db) => {
        const clamped = Math.max(-18, Math.min(18, db));
        return padT + ((18 - clamped) / 36) * plotH;
      };
      const fToX = (f) => (Math.log(f / fMin) / logSpan) * W;

      const pts = [];
      const steps = 76;
      for (let k = 0; k <= steps; k++) {
        const f = fMin * Math.pow(fMax / fMin, k / steps);
        const w = (2 * Math.PI * f) / SAMPLE_RATE;
        let db = 0;
        for (let s = 0; s < sections.length; s++) {
          const bq = sections[s];
          db += 10 * Math.log10(Math.max(1e-9, biquadMagSq(bq[0], bq[1], bq[2], bq[3], bq[4], bq[5], w)));
        }
        pts.push([((k / steps) * W).toFixed(1), dbToY(db).toFixed(1)]);
      }

      const linePath = "M " + pts.map((p) => p[0] + " " + p[1]).join(" L ");
      const zeroY = dbToY(0).toFixed(1);
      const areaPath = `${linePath} L ${W} ${zeroY} L 0 ${zeroY} Z`;

      const gridFreqs = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
      const vLines = gridFreqs.map((f, idx) => {
        const x = fToX(f).toFixed(1);
        return `<line x1="${x}" y1="${padT}" x2="${x}" y2="${H - padB}" stroke="#192436" stroke-width="1"/>` +
               `<text x="${x}" y="${H - 4}" fill="#647894" font-size="9" font-family="monospace" text-anchor="middle">${EQ_LABELS[idx]}</text>`;
      }).join("");

      const hLines = [-12, 0, 12].map((db) => {
        const y = dbToY(db).toFixed(1);
        const col = db === 0 ? "#304463" : "#182233";
        const dash = db === 0 ? "" : ' stroke-dasharray="3 3"';
        return `<line x1="0" y1="${y}" x2="${W}" y2="${y}" stroke="${col}" stroke-width="1"${dash}/>`;
      }).join("");

      let xoverMarkers = "";
      if (hp > 0) {
        const x = fToX(Math.max(fMin, Math.min(fMax, hp))).toFixed(1);
        xoverMarkers += `<line x1="${x}" y1="${padT}" x2="${x}" y2="${H - padB}" stroke="#22d3ee" stroke-opacity="0.55" stroke-width="1.2" stroke-dasharray="3 2"/>`;
      }
      if (lp > 0) {
        const x = fToX(Math.max(fMin, Math.min(fMax, lp))).toFixed(1);
        xoverMarkers += `<line x1="${x}" y1="${padT}" x2="${x}" y2="${H - padB}" stroke="#f59e0b" stroke-opacity="0.65" stroke-width="1.2" stroke-dasharray="3 2"/>`;
      }

      const gradId = `${svgEl.id || "dsp"}-fill-grad`;
      svgEl.innerHTML =
        `<defs>` +
          `<linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">` +
            `<stop offset="0%" stop-color="#22d3ee" stop-opacity="0.28"/>` +
            `<stop offset="100%" stop-color="#22d3ee" stop-opacity="0.02"/>` +
          `</linearGradient>` +
        `</defs>` +
        `${vLines}${hLines}${xoverMarkers}` +
        `<path d="${areaPath}" fill="url(#${gradId})"/>` +
        `<path d="${linePath}" fill="none" stroke="#22d3ee" stroke-width="2" stroke-linejoin="round"/>`;
    }

    // =========================================================================
    // Toast Helper & Network API Helpers
    // =========================================================================
    function showToast(message, kind = "info") {
      const region = document.getElementById("toast-region");
      const toast = document.createElement("div");
      toast.className = `toast ${kind}`;
      toast.textContent = message;
      region.appendChild(toast);
      setTimeout(() => {
        toast.style.opacity = "0";
        toast.style.transition = "opacity 0.2s ease";
        setTimeout(() => toast.remove(), 220);
      }, 2800);
    }

    async function apiPost(url, payload = {}, { silent = false, refreshAfter = true } = {}) {
      try {
        const res = await fetch(url, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload)
        });
        let data = null;
        try {
          data = await res.json();
        } catch (_) {
          data = null;
        }
        if (!res.ok || (data && data.ok === false)) {
          const errMsg = (data && data.error) || `Request failed (${res.status})`;
          showToast(errMsg, "error");
          return null;
        }
        if (refreshAfter) {
          scheduleImmediatePoll();
        }
        return data;
      } catch (err) {
        if (!silent) {
          showToast(`Local server unreachable: ${err.message}`, "error");
        }
        return null;
      }
    }

    // =========================================================================
    // Build Static EQ DOM (Follow Read-Only + Lead Interactive Sliders)
    // =========================================================================
    const roEqFills = [];
    const roEqVals = [];
    const leadEqSliders = [];
    const leadEqOuts = [];

    function buildEqDom() {
      // Follow Read-Only 10-band visualizer
      const roGrid = document.getElementById("ro-eq-grid");
      roGrid.innerHTML = "";
      EQ_LABELS.forEach((lbl, idx) => {
        const col = document.createElement("div");
        col.className = "ro-eq-col";

        const val = document.createElement("span");
        val.className = "ro-eq-val mono";
        val.textContent = "0.0";

        const well = document.createElement("div");
        well.className = "ro-eq-bar-well";

        const zero = document.createElement("div");
        zero.className = "ro-eq-zero";

        const fill = document.createElement("div");
        fill.className = "ro-eq-fill";
        fill.style.top = "50%";
        fill.style.height = "0%";

        well.append(zero, fill);

        const freq = document.createElement("span");
        freq.className = "ro-eq-freq mono";
        freq.textContent = lbl;

        col.append(val, well, freq);
        roGrid.appendChild(col);
        roEqFills.push(fill);
        roEqVals.push(val);
      });

      // Lead Interactive 10-band sliders
      const leadGrid = document.getElementById("lead-eq-grid");
      leadGrid.innerHTML = "";
      EQ_BANDS_HZ.forEach((hz, idx) => {
        const row = document.createElement("div");
        row.className = "eq-band-row";

        const label = document.createElement("label");
        label.className = "eq-freq-label mono";
        label.htmlFor = `eq-band-${idx}`;
        label.textContent = `${EQ_LABELS[idx]}`;
        label.title = `${hz} Hz`;

        const slider = document.createElement("input");
        slider.id = `eq-band-${idx}`;
        slider.type = "range";
        slider.className = "bipolar";
        slider.min = "-12";
        slider.max = "12";
        slider.step = "0.5";
        slider.value = "0";
        slider.setAttribute("aria-label", `${hz} Hz gain`);
        slider.setAttribute("aria-valuetext", "0.0 dB");
        syncSliderVisual(slider);

        const out = document.createElement("output");
        out.className = "eq-db-out mono";
        out.htmlFor = slider.id;
        out.textContent = "0.0 dB";

        const lockKey = `eq-${idx}`;
        bindDragLifecycle(slider, lockKey);
        slider.addEventListener("input", () => {
          const val = parseFloat(slider.value) || 0;
          updateEqRowVisual(idx, val);
          if (localNodeDraft) {
            localNodeDraft.dsp.eq_gains_db[idx] = val;
            renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
            sendDspThrottled(selectedNodeId, cloneDsp(localNodeDraft.dsp));
          }
        });
        slider.addEventListener("change", () => {
          if (localNodeDraft) {
            sendDspThrottled.flush(selectedNodeId, cloneDsp(localNodeDraft.dsp));
          }
        });
        slider.addEventListener("dblclick", () => {
          if (!localNodeDraft || !selectedNodeId) return;
          markControlHold(lockKey, 700);
          updateEqRowVisual(idx, 0);
          localNodeDraft.dsp.eq_gains_db[idx] = 0;
          renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
          apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
        });

        row.append(label, slider, out);
        leadGrid.appendChild(row);
        leadEqSliders.push(slider);
        leadEqOuts.push(out);
      });
    }

    function updateEqRowVisual(idx, db) {
      const slider = leadEqSliders[idx];
      const out = leadEqOuts[idx];
      const val = Number(db) || 0;
      slider.value = String(val);
      slider.classList.toggle("amber-slider", val < -0.05);
      slider.setAttribute("aria-valuetext", formatSignedDb(val));
      syncSliderVisual(slider);

      out.textContent = formatSignedDb(val);
      out.classList.toggle("pos", val > 0.05);
      out.classList.toggle("neg", val < -0.05);
    }

    function cloneDsp(dsp) {
      const gains = Array.isArray(dsp && dsp.eq_gains_db) ? dsp.eq_gains_db.slice(0, 10) : [];
      while (gains.length < 10) gains.push(0);
      return {
        channel_mode: (dsp && dsp.channel_mode) || "STEREO",
        stereo_width: Number(dsp && dsp.stereo_width != null ? dsp.stereo_width : 1.0),
        invert_phase: Boolean(dsp && dsp.invert_phase),
        eq_gains_db: gains.map((g) => Number(g) || 0),
        hp_hz: Number(dsp && dsp.hp_hz ? dsp.hp_hz : 0),
        lp_hz: Number(dsp && dsp.lp_hz ? dsp.lp_hz : 0),
        limiter: dsp && dsp.limiter !== undefined ? Boolean(dsp.limiter) : true
      };
    }

    // =========================================================================
    // Throttled Live Senders
    // =========================================================================
    const sendDspThrottled = createThrottledSender((nodeId, dsp) => {
      if (!nodeId || !dsp) return;
      apiPost("/api/lead/node/dsp", { node_id: nodeId, dsp }, { silent: true, refreshAfter: false });
    }, 70);

    const sendDelayThrottled = createThrottledSender((nodeId, delayMs) => {
      if (!nodeId) return;
      apiPost("/api/lead/node/delay", { node_id: nodeId, delay_ms: delayMs }, { silent: true, refreshAfter: false });
    }, 65);

    const sendVolumeThrottled = createThrottledSender((nodeId, volume) => {
      if (!nodeId) return;
      apiPost("/api/lead/node/volume", { node_id: nodeId, volume }, { silent: true, refreshAfter: false });
    }, 65);

    const sendWooferLpThrottled = createThrottledSender((lpHz, swap21) => {
      apiPost(
        "/api/lead/preset",
        { preset_id: "2_1_woofer_bar", woofer_lp_hz: lpHz, swap_2_1: swap21 },
        { silent: true, refreshAfter: true }
      );
    }, 85);

    // =========================================================================
    // Render Header
    // =========================================================================
    function renderHeader(state) {
      // Device name input (never overwrite while editing)
      const nameInput = document.getElementById("device-name-input");
      if (document.activeElement !== nameInput && !isControlLocked("device-name")) {
        nameInput.value = state.device_name || "";
      }

      // Local IP badge
      const ips = Array.isArray(state.local_ips) && state.local_ips.length ? state.local_ips : ["127.0.0.1"];
      const ipText = document.getElementById("local-ip-text");
      const ipBtn = document.getElementById("local-ip-btn");
      ipText.textContent = ips[0];
      ipBtn.dataset.ip = ips[0];
      ipBtn.title = ips.length > 1
        ? `Click to copy ${ips[0]} (All interfaces: ${ips.join(", ")})`
        : `Click to copy ${ips[0]}`;

      // Mode segmented control
      const mode = state.mode === "lead" ? "lead" : "follow";
      const followBtn = document.getElementById("mode-follow-btn");
      const leadBtn = document.getElementById("mode-lead-btn");
      followBtn.classList.toggle("active", mode === "follow");
      followBtn.setAttribute("aria-checked", String(mode === "follow"));
      leadBtn.classList.toggle("active", mode === "lead");
      leadBtn.setAttribute("aria-checked", String(mode === "lead"));

      document.getElementById("follow-view").classList.toggle("hidden", mode !== "follow");
      document.getElementById("lead-view").classList.toggle("hidden", mode !== "lead");

      // Output devices select (diffed so popup never closes during poll)
      const select = document.getElementById("output-device-select");
      const devices = Array.isArray(state.devices) ? state.devices : [];
      const devSig = JSON.stringify(devices.map((d) => [d.id, d.name, d.hostapi, d.is_default]));
      if (devSig !== lastDeviceSig && document.activeElement !== select) {
        lastDeviceSig = devSig;
        const frag = document.createDocumentFragment();
        const defOpt = document.createElement("option");
        defOpt.value = "";
        defOpt.textContent = "System Default Output";
        frag.appendChild(defOpt);

        devices.forEach((d) => {
          const opt = document.createElement("option");
          opt.value = String(d.id);
          const apiTag = d.hostapi ? ` [${d.hostapi.replace("Windows ", "")}]` : "";
          const defTag = d.is_default ? " ★" : "";
          opt.textContent = `${d.name}${apiTag}${defTag}`;
          frag.appendChild(opt);
        });
        select.innerHTML = "";
        select.appendChild(frag);
      }

      if (document.activeElement !== select && !isControlLocked("output-device")) {
        const targetVal = state.selected_device_id === null || state.selected_device_id === undefined
          ? ""
          : String(state.selected_device_id);
        if (select.value !== targetVal) {
          select.value = targetVal;
        }
      }
    }

    // =========================================================================
    // Render FOLLOW View
    // =========================================================================
    function renderFollowView(state) {
      const f = state.follow || {};
      const stats = f.stats || {};
      const dsp = cloneDsp(f.dsp);
      const connected = Boolean(f.connected);

      // Connection badge & Disconnect button
      const connBadge = document.getElementById("follow-conn-badge");
      if (connected) {
        connBadge.className = "badge green";
        connBadge.textContent = f.leader_name
          ? `Connected · ${f.leader_name}`
          : `Connected · ${f.leader_ip || ""}`;
      } else {
        connBadge.className = "badge";
        connBadge.textContent = "Disconnected";
      }
      document.getElementById("follow-disconnect-btn").disabled = !connected;

      // Play state badge
      const playBadge = document.getElementById("follow-play-badge");
      if (connected && f.playing) {
        playBadge.className = "badge cyan";
        playBadge.textContent = "Streaming Live";
      } else if (connected) {
        playBadge.className = "badge amber";
        playBadge.textContent = "Paused / Standby";
      } else {
        playBadge.className = "badge";
        playBadge.textContent = "Idle";
      }

      // Auto-discovered leaders list (diffed cleanly)
      const leaders = Array.isArray(f.discovered_leaders) ? f.discovered_leaders : [];
      const discSig = JSON.stringify([
        connected,
        f.leader_ip,
        leaders.map((l) => [l.ip, l.name, l.tcp_port, Math.round(Number(l.last_seen_ago_s) || 0)])
      ]);
      if (discSig !== lastDiscoveredSig) {
        lastDiscoveredSig = discSig;
        const listEl = document.getElementById("discovered-leaders-list");
        if (!leaders.length) {
          listEl.innerHTML = '<div class="empty-well">Listening for SyncMesh Leader beacons on UDP 47470…</div>';
        } else {
          listEl.innerHTML = "";
          leaders.forEach((leader) => {
            const isThisConnected = connected && f.leader_ip === leader.ip;
            const row = document.createElement("div");
            row.className = `leader-item${isThisConnected ? " connected-item" : ""}`;

            const info = document.createElement("div");
            info.className = "leader-info";

            const nameEl = document.createElement("div");
            nameEl.className = "leader-name";
            nameEl.textContent = leader.name || "SyncMesh Leader";

            const ago = Number(leader.last_seen_ago_s) || 0;
            const metaEl = document.createElement("div");
            metaEl.className = "leader-meta mono";
            metaEl.textContent = `${leader.ip}:${leader.tcp_port || 47471} · seen ${ago < 1 ? "now" : `${ago.toFixed(0)}s ago`}`;

            info.append(nameEl, metaEl);

            const actionBtn = document.createElement("button");
            actionBtn.type = "button";
            if (isThisConnected) {
              actionBtn.className = "btn btn-xs active-pill";
              actionBtn.textContent = "Connected";
              actionBtn.disabled = true;
            } else {
              actionBtn.className = "btn btn-primary btn-xs";
              actionBtn.textContent = "Connect";
              actionBtn.addEventListener("click", async () => {
                const res = await apiPost("/api/follow/connect", {
                  ip: leader.ip,
                  tcp_port: leader.tcp_port || 47471
                });
                if (res !== null) {
                  showToast(`Connecting to ${leader.name || leader.ip}…`, "success");
                }
              });
            }

            row.append(info, actionBtn);
            listEl.appendChild(row);
          });
        }
      }

      // Live Telemetry numbers
      const offsetEl = document.getElementById("tel-offset");
      const clockStateEl = document.getElementById("tel-clock-state");
      if (connected && f.clock_synced) {
        const off = Number(f.clock_offset_ms) || 0;
        offsetEl.textContent = `${off >= 0 ? "+" : ""}${off.toFixed(2)} ms`;
        offsetEl.style.color = "var(--accent-cyan)";
        clockStateEl.textContent = "Clock locked (NTP)";
      } else {
        offsetEl.textContent = "-- ms";
        offsetEl.style.color = "var(--text-muted)";
        clockStateEl.textContent = connected ? "Acquiring sync…" : "Not connected";
      }

      const rttEl = document.getElementById("tel-rtt");
      if (connected && f.rtt_ms != null) {
        const rtt = Number(f.rtt_ms) || 0;
        rttEl.textContent = `${rtt.toFixed(1)} ms`;
        rttEl.style.color = rtt < 15 ? "#34d399" : (rtt < 40 ? "#fbbf24" : "#f87171");
      } else {
        rttEl.textContent = "-- ms";
        rttEl.style.color = "var(--text-muted)";
      }

      const rx = Number(stats.rx_packets) || 0;
      const played = Number(stats.played_frames) || 0;
      const late = Number(stats.dropped_late) || 0;
      const gaps = Number(stats.silence_frames) || 0;
      const qDepth = Number(stats.queue_depth) || 0;

      document.getElementById("tel-rx").textContent = rx.toLocaleString();
      document.getElementById("tel-played").textContent = `Played: ${played.toLocaleString()}`;
      const dropsEl = document.getElementById("tel-drops");
      dropsEl.textContent = `${late} late`;
      dropsEl.style.color = late > 0 ? "#fbbf24" : "var(--text-primary)";
      document.getElementById("tel-gaps").textContent = `Gaps: ${gaps} · Q: ${qDepth}`;

      document.getElementById("follow-leader-label").textContent = connected
        ? `${f.leader_name || "Leader"} (${f.leader_ip || ""})`
        : "No leader connected";

      updateVuBar(document.getElementById("follow-vu-l"), document.getElementById("follow-db-l"), stats.rms_l);
      updateVuBar(document.getElementById("follow-vu-r"), document.getElementById("follow-db-r"), stats.rms_r);

      // Read-Only DSP Inspector
      document.getElementById("ro-role").textContent = dsp.channel_mode;
      document.getElementById("ro-width").textContent = `${dsp.stereo_width.toFixed(2)}×`;

      const roPhase = document.getElementById("ro-phase");
      roPhase.textContent = dsp.invert_phase ? "180° INV" : "0° NORM";
      roPhase.style.color = dsp.invert_phase ? "#fbbf24" : "var(--text-primary)";

      document.getElementById("ro-hp").textContent = formatHz(dsp.hp_hz);
      document.getElementById("ro-lp").textContent = formatHz(dsp.lp_hz);
      document.getElementById("ro-delay").textContent = formatSignedMs(f.delay_ms);
      document.getElementById("ro-vol").textContent = `${Math.round((Number(f.volume != null ? f.volume : 1) || 0) * 100)}%`;

      const roLim = document.getElementById("ro-limiter");
      roLim.textContent = dsp.limiter ? "ON" : "BYPASS";
      roLim.style.color = dsp.limiter ? "#34d399" : "#fbbf24";

      renderDspCurve(document.getElementById("follow-dsp-svg"), dsp);

      dsp.eq_gains_db.forEach((g, idx) => {
        const val = Number(g) || 0;
        const fill = roEqFills[idx];
        const txt = roEqVals[idx];
        if (!fill || !txt) return;
        const pct = Math.min(50, (Math.abs(val) / 12) * 50);
        if (val >= 0) {
          fill.style.top = `${50 - pct}%`;
          fill.style.height = `${pct}%`;
          fill.style.background = "var(--accent-cyan)";
        } else {
          fill.style.top = "50%";
          fill.style.height = `${pct}%`;
          fill.style.background = "var(--accent-amber)";
        }
        txt.textContent = val > 0 ? `+${val.toFixed(1)}` : val.toFixed(1);
        txt.style.color = val > 0.05 ? "var(--accent-cyan)" : (val < -0.05 ? "#fbbf24" : "var(--text-muted)");
      });
    }

    // =========================================================================
    // Render LEAD View
    // =========================================================================
    function renderLeadView(state) {
      const lead = state.lead || {};
      const playing = Boolean(lead.playing);

      // Transport Play/Pause button
      const playBtn = document.getElementById("lead-play-btn");
      playBtn.classList.toggle("playing", playing);
      playBtn.setAttribute("aria-pressed", String(playing));
      document.getElementById("lead-play-text").textContent = playing ? "PAUSE" : "PLAY";
      document.getElementById("lead-play-icon").innerHTML = playing
        ? '<path d="M6 5h4v14H6zm8 0h4v14h-4z"/>'
        : '<path d="M8 5v14l11-7z"/>';

      // Source display
      const srcType = lead.source_type === "file" ? "file" : "test_tone";
      const srcBadge = document.getElementById("source-type-badge");
      srcBadge.textContent = srcType === "file" ? "AUDIO FILE" : "TEST GROOVE";
      srcBadge.className = srcType === "file" ? "badge amber" : "badge cyan";
      document.getElementById("source-label-text").textContent =
        lead.source_label || (srcType === "file" ? (lead.source_path || "Audio File") : "Built-in Sync Test Groove");

      document.getElementById("source-test-btn").classList.toggle("active-pill", srcType === "test_tone");

      const fileInput = document.getElementById("source-file-input");
      if (lead.source_path && !fileInput.value && document.activeElement !== fileInput) {
        fileInput.value = lead.source_path;
      }

      // Room Presets highlight & 2.1 controls
      const activePreset = lead.active_preset || "";
      document.getElementById("active-preset-badge").textContent = activePreset
        ? `Active: ${activePreset}`
        : "Manual Mix";

      ["2_1_woofer_bar", "true_stereo", "party_360", "flat"].forEach((pid) => {
        const card = document.getElementById(`preset-card-${pid}`);
        if (!card) return;
        card.classList.toggle("active", pid !== "2_1_woofer_bar" && activePreset === pid);
        card.classList.toggle("active-21", pid === "2_1_woofer_bar" && activePreset === pid);
      });

      const swap21 = Boolean(lead.swap_2_1);
      const swapBtn = document.getElementById("swap-21-btn");
      swapBtn.classList.toggle("active-amber", swap21);
      document.getElementById("swap-21-state").textContent = swap21 ? "Swapped roles" : "Standard roles";

      const wooferSlider = document.getElementById("woofer-lp-slider");
      if (!isControlLocked("woofer-lp")) {
        const lpVal = Math.round(Number(lead.woofer_lp_hz || 250));
        wooferSlider.value = String(Math.min(400, Math.max(80, lpVal)));
        wooferSlider.setAttribute("aria-valuetext", `${wooferSlider.value} Hz`);
        syncSliderVisual(wooferSlider);
        document.getElementById("woofer-lp-val").textContent = `${wooferSlider.value} Hz`;
      }

      // Custom presets chips
      const customList = Array.isArray(lead.custom_presets) ? lead.custom_presets : [];
      const customNames = customList.map((p) => (typeof p === "string" ? p : p.name)).filter(Boolean);
      const customSig = JSON.stringify([activePreset, customNames]);
      if (customSig !== lastCustomPresetsSig) {
        lastCustomPresetsSig = customSig;
        const container = document.getElementById("custom-presets-list");
        if (!customNames.length) {
          container.innerHTML = '<span style="font-size:12px; color:var(--text-muted);">No saved custom presets yet.</span>';
        } else {
          container.innerHTML = "";
          customNames.forEach((name) => {
            const chip = document.createElement("div");
            chip.className = `preset-chip${activePreset === name ? " active" : ""}`;

            const applyBtn = document.createElement("button");
            applyBtn.type = "button";
            applyBtn.className = "preset-chip-apply";
            applyBtn.textContent = name;
            applyBtn.addEventListener("click", async () => {
              clearInspectorHolds();
              const res = await apiPost("/api/lead/preset", { preset_id: name });
              if (res !== null) showToast(`Applied preset "${name}"`, "success");
            });

            const delBtn = document.createElement("button");
            delBtn.type = "button";
            delBtn.className = "preset-chip-del";
            delBtn.title = `Delete preset "${name}"`;
            delBtn.setAttribute("aria-label", `Delete preset ${name}`);
            delBtn.textContent = "×";
            delBtn.addEventListener("click", async () => {
              const res = await apiPost("/api/lead/presets/delete", { name });
              if (res !== null) showToast(`Deleted preset "${name}"`, "info");
            });

            chip.append(applyBtn, delBtn);
            container.appendChild(chip);
          });
        }
      }

      // Speaker Roster & Selection
      const nodes = Array.isArray(lead.nodes) ? lead.nodes : [];
      document.getElementById("node-count-badge").textContent =
        `${nodes.length} ${nodes.length === 1 ? "Node" : "Nodes"}`;

      if (!nodes.some((n) => n.id === selectedNodeId)) {
        selectedNodeId = nodes.length ? nodes[0].id : null;
        clearInspectorHolds();
      }

      renderNodeCards(nodes);

      const selectedNode = nodes.find((n) => n.id === selectedNodeId) || null;
      renderSelectedInspector(selectedNode);
    }

    function platformIconSvg(platform) {
      if (String(platform || "").toLowerCase() === "android") {
        return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="6" y="2.5" width="12" height="19" rx="2.5" stroke="currentColor" stroke-width="1.9"/><circle cx="12" cy="18" r="1" fill="currentColor"/></svg>';
      }
      return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none"><rect x="3" y="4" width="18" height="12" rx="2" stroke="currentColor" stroke-width="1.9"/><path d="M8 20h8M12 16v4" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>';
    }

    function renderNodeCards(nodes) {
      const container = document.getElementById("speaker-nodes-list");
      const idsSig = JSON.stringify(nodes.map((n) => n.id));

      if (!nodes.length) {
        if (lastNodeIdsSig !== "[]") {
          lastNodeIdsSig = "[]";
          container.innerHTML = '<div class="empty-well">No playback nodes available.</div>';
        }
        return;
      }

      // Rebuild DOM only when roster membership changes (preserves click & focus)
      if (idsSig !== lastNodeIdsSig) {
        lastNodeIdsSig = idsSig;
        container.innerHTML = "";
        nodes.forEach((node) => {
          const card = document.createElement("button");
          card.type = "button";
          card.className = "node-card";
          card.dataset.nodeId = node.id;
          card.innerHTML = `
            <div class="node-top">
              <div class="node-name-wrap">
                <span class="platform-icon ${String(node.platform || "").toLowerCase() === "android" ? "android" : ""}" aria-hidden="true">
                  ${platformIconSvg(node.platform)}
                </span>
                <div class="node-title-block">
                  <div class="node-name" data-field="name"></div>
                  <div class="node-ip mono" data-field="ip"></div>
                </div>
              </div>
              <span class="badge" data-field="kind"></span>
            </div>
            <div class="node-badges">
              <span class="badge cyan mono" data-field="role"></span>
              <span class="badge mono" data-field="delay"></span>
              <span class="badge mono" data-field="vol"></span>
            </div>
            <div class="vu-stack">
              <div class="vu-row compact">
                <span class="vu-ch mono">L</span>
                <div class="vu-track"><div class="vu-fill" data-field="vu-l"></div></div>
              </div>
              <div class="vu-row compact">
                <span class="vu-ch mono">R</span>
                <div class="vu-track"><div class="vu-fill" data-field="vu-r"></div></div>
              </div>
            </div>
          `;
          card.addEventListener("click", () => {
            if (selectedNodeId !== node.id) {
              selectedNodeId = node.id;
              clearInspectorHolds();
              localNodeDraft = null;
              if (appState) renderLeadView(appState);
            }
          });
          container.appendChild(card);
        });
      }

      // Update live card contents in place
      nodes.forEach((node) => {
        const card = container.querySelector(`.node-card[data-node-id="${CSS.escape(node.id)}"]`);
        if (!card) return;
        const isSel = node.id === selectedNodeId;
        card.classList.toggle("selected", isSel);
        card.setAttribute("aria-pressed", String(isSel));

        const stats = node.stats || {};
        const dsp = node.dsp || {};
        card.querySelector('[data-field="name"]').textContent = node.name || node.id;
        const rttPart = !node.is_leader && stats.rtt_ms != null ? ` · ${Number(stats.rtt_ms).toFixed(1)} ms RTT` : "";
        card.querySelector('[data-field="ip"]').textContent = `${node.ip || "local"}${rttPart}`;

        const kindEl = card.querySelector('[data-field="kind"]');
        kindEl.textContent = node.is_leader ? "Leader" : (node.platform || "Follower");
        kindEl.className = node.is_leader ? "badge amber" : "badge green";

        card.querySelector('[data-field="role"]').textContent = dsp.channel_mode || "STEREO";
        card.querySelector('[data-field="delay"]').textContent = formatSignedMs(node.delay_ms);
        card.querySelector('[data-field="vol"]').textContent = `${Math.round((Number(node.volume != null ? node.volume : 1) || 0) * 100)}%`;

        updateVuBar(card.querySelector('[data-field="vu-l"]'), null, stats.rms_l);
        updateVuBar(card.querySelector('[data-field="vu-r"]'), null, stats.rms_r);
      });
    }

    function renderSelectedInspector(node) {
      if (!node) {
        document.getElementById("insp-node-subtitle").textContent = "No speaker selected";
        return;
      }

      const serverDsp = cloneDsp(node.dsp);
      const serverDelay = Math.round(Number(node.delay_ms) || 0);
      const serverVol = Math.round((Number(node.volume != null ? node.volume : 1) || 0) * 100);
      const stats = node.stats || {};

      // Maintain merged draft so locked sliders keep user's in-flight values
      if (!localNodeDraft || localNodeDraft.id !== node.id) {
        localNodeDraft = { id: node.id, dsp: serverDsp, delay_ms: serverDelay, volume_pct: serverVol };
      } else {
        if (!isControlLocked("role")) localNodeDraft.dsp.channel_mode = serverDsp.channel_mode;
        if (!isControlLocked("width")) localNodeDraft.dsp.stereo_width = serverDsp.stereo_width;
        if (!isControlLocked("phase")) localNodeDraft.dsp.invert_phase = serverDsp.invert_phase;
        if (!isControlLocked("limiter")) localNodeDraft.dsp.limiter = serverDsp.limiter;
        if (!isControlLocked("hp")) localNodeDraft.dsp.hp_hz = serverDsp.hp_hz;
        if (!isControlLocked("lp")) localNodeDraft.dsp.lp_hz = serverDsp.lp_hz;
        for (let i = 0; i < 10; i++) {
          if (!isControlLocked(`eq-${i}`)) localNodeDraft.dsp.eq_gains_db[i] = serverDsp.eq_gains_db[i];
        }
        if (!isControlLocked("delay")) localNodeDraft.delay_ms = serverDelay;
        if (!isControlLocked("volume")) localNodeDraft.volume_pct = serverVol;
      }

      const d = localNodeDraft;

      // Header & VU
      document.getElementById("insp-node-subtitle").textContent =
        `${node.name || node.id} · ${node.ip || "local"} · ${node.platform || "pc"}`;
      const badgeEl = document.getElementById("insp-node-badge");
      badgeEl.textContent = node.is_leader ? "Leader (This PC)" : "Follower";
      badgeEl.className = node.is_leader ? "badge amber" : "badge green";

      const rttEl = document.getElementById("insp-node-rtt");
      rttEl.textContent = node.is_leader
        ? "0.0 ms Local"
        : (stats.rtt_ms != null ? `${Number(stats.rtt_ms).toFixed(1)} ms RTT` : "Connected");

      updateVuBar(document.getElementById("insp-vu-l"), document.getElementById("insp-db-l"), stats.rms_l);
      updateVuBar(document.getElementById("insp-vu-r"), document.getElementById("insp-db-r"), stats.rms_r);

      // Channel role pills
      const role = d.dsp.channel_mode;
      document.getElementById("insp-role-hint").textContent = ROLE_HINTS[role] || "";
      document.querySelectorAll("#role-pills [data-role]").forEach((btn) => {
        btn.classList.toggle("active-pill", btn.dataset.role === role);
      });

      // Highlight Stereo Width when WIDE_360
      const widthField = document.getElementById("width-field");
      widthField.classList.toggle("highlighted", role === "WIDE_360");
      widthField.classList.toggle("dimmed", role !== "WIDE_360");
      document.getElementById("width-mode-note").textContent =
        role === "WIDE_360" ? "(Active)" : "(WIDE_360 only)";

      if (!isControlLocked("width")) {
        const wSlider = document.getElementById("insp-width-slider");
        wSlider.value = d.dsp.stereo_width.toFixed(2);
        wSlider.setAttribute("aria-valuetext", `${d.dsp.stereo_width.toFixed(2)}x`);
        syncSliderVisual(wSlider);
        document.getElementById("insp-width-val").textContent = `${d.dsp.stereo_width.toFixed(2)}×`;
      }

      if (!isControlLocked("volume")) {
        const vSlider = document.getElementById("insp-volume-slider");
        vSlider.value = String(d.volume_pct);
        vSlider.setAttribute("aria-valuetext", `${d.volume_pct} percent`);
        syncSliderVisual(vSlider);
        document.getElementById("insp-volume-val").textContent = `${d.volume_pct}%`;
      }

      if (!isControlLocked("delay")) {
        const dSlider = document.getElementById("insp-delay-slider");
        dSlider.value = String(d.delay_ms);
        dSlider.setAttribute("aria-valuetext", formatSignedMs(d.delay_ms));
        syncSliderVisual(dSlider);
        document.getElementById("insp-delay-val").textContent = formatSignedMs(d.delay_ms);
      }

      if (!isControlLocked("phase")) {
        setSwitchChecked(document.getElementById("insp-phase-switch"), d.dsp.invert_phase);
      }
      if (!isControlLocked("limiter")) {
        setSwitchChecked(document.getElementById("insp-limiter-switch"), d.dsp.limiter);
      }

      if (!isControlLocked("hp")) {
        updateHpVisual(d.dsp.hp_hz);
      }
      if (!isControlLocked("lp")) {
        updateLpVisual(d.dsp.lp_hz);
      }

      for (let i = 0; i < 10; i++) {
        if (!isControlLocked(`eq-${i}`)) {
          updateEqRowVisual(i, d.dsp.eq_gains_db[i]);
        }
      }

      renderDspCurve(document.getElementById("lead-dsp-svg"), d.dsp);
    }

    function updateHpVisual(hz) {
      const f = Number(hz) || 0;
      const slider = document.getElementById("insp-hp-slider");
      slider.value = String(hpHzToSlider(f));
      const label = formatHz(f);
      slider.setAttribute("aria-valuetext", label);
      syncSliderVisual(slider);
      document.getElementById("insp-hp-val").textContent = label;
      document.querySelectorAll("#hp-presets [data-hp]").forEach((btn) => {
        const target = Number(btn.dataset.hp);
        btn.classList.toggle("active-pill", Math.abs(f - target) < 2);
      });
    }

    function updateLpVisual(hz) {
      const f = Number(hz) || 0;
      const slider = document.getElementById("insp-lp-slider");
      slider.value = String(lpHzToSlider(f));
      const label = formatHz(f);
      slider.setAttribute("aria-valuetext", label);
      syncSliderVisual(slider);
      document.getElementById("insp-lp-val").textContent = label;
      document.querySelectorAll("#lp-presets [data-lp]").forEach((btn) => {
        const target = Number(btn.dataset.lp);
        btn.classList.toggle("active-amber", Math.abs(f - target) < 2);
      });
    }

    // =========================================================================
    // Event Wiring
    // =========================================================================
    function bindEvents() {
      // Rename device
      const nameInput = document.getElementById("device-name-input");
      const commitName = async () => {
        const val = nameInput.value.trim();
        if (!val || (appState && val === appState.device_name)) return;
        markControlHold("device-name", 1200);
        const res = await apiPost("/api/device-name", { name: val });
        if (res !== null) showToast(`Device renamed to "${val}"`, "success");
      };
      nameInput.addEventListener("keydown", (e) => {
        if (e.key === "Enter") {
          e.preventDefault();
          nameInput.blur();
        }
      });
      nameInput.addEventListener("blur", commitName);

      // Copy Local IP
      document.getElementById("local-ip-btn").addEventListener("click", async () => {
        const ip = document.getElementById("local-ip-btn").dataset.ip || "127.0.0.1";
        try {
          if (navigator.clipboard && navigator.clipboard.writeText) {
            await navigator.clipboard.writeText(ip);
            showToast(`Copied LAN IP: ${ip}`, "success");
          } else {
            showToast(`Local IP: ${ip}`, "info");
          }
        } catch (_) {
          showToast(`Local IP: ${ip}`, "info");
        }
      });

      // Mode switch
      ["mode-follow-btn", "mode-lead-btn"].forEach((id) => {
        document.getElementById(id).addEventListener("click", async (e) => {
          const mode = e.currentTarget.dataset.mode;
          clearInspectorHolds();
          await apiPost("/api/mode", { mode });
        });
      });

      // Output Audio Device selection & refresh
      document.getElementById("output-device-select").addEventListener("change", async (e) => {
        const raw = e.target.value;
        const deviceId = raw === "" ? null : parseInt(raw, 10);
        markControlHold("output-device", 1500);
        const res = await apiPost("/api/output-device", { device_id: deviceId });
        if (res !== null) showToast("Switched audio output device", "success");
      });

      document.getElementById("refresh-devices-btn").addEventListener("click", async () => {
        const icon = document.getElementById("refresh-devices-icon");
        icon.classList.add("spin");
        const res = await apiPost("/api/refresh-devices", {});
        setTimeout(() => icon.classList.remove("spin"), 350);
        if (res !== null) showToast("Refreshed audio output devices", "info");
      });

      // Follow: manual connect & disconnect
      document.getElementById("manual-connect-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const ip = document.getElementById("manual-ip-input").value.trim();
        const port = parseInt(document.getElementById("manual-port-input").value, 10) || 47471;
        if (!ip) {
          showToast("Enter a Leader IPv4 address (e.g. 192.168.43.1)", "error");
          return;
        }
        const res = await apiPost("/api/follow/connect", { ip, tcp_port: port });
        if (res !== null) showToast(`Connecting to ${ip}:${port}…`, "success");
      });

      document.getElementById("follow-disconnect-btn").addEventListener("click", async () => {
        const res = await apiPost("/api/follow/disconnect", {});
        if (res !== null) showToast("Disconnected from Leader", "info");
      });

      // Lead: Play / Pause & Source controls
      document.getElementById("lead-play-btn").addEventListener("click", async () => {
        const isPlaying = Boolean(appState && appState.lead && appState.lead.playing);
        await apiPost("/api/lead/playback", { playing: !isPlaying });
      });

      document.getElementById("source-test-btn").addEventListener("click", async () => {
        const res = await apiPost("/api/lead/source", { type: "test_tone" });
        if (res !== null) showToast("Loaded Built-in Sync Test Groove", "success");
      });

      document.getElementById("source-file-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const path = document.getElementById("source-file-input").value.trim();
        if (!path) {
          showToast("Enter a full WAV or MP3 file path", "error");
          return;
        }
        const res = await apiPost("/api/lead/source", { type: "file", path });
        if (res !== null) showToast("Loaded local audio file", "success");
      });

      // Lead: One-Tap Presets
      document.querySelectorAll("[data-preset]").forEach((btn) => {
        btn.addEventListener("click", async () => {
          const presetId = btn.dataset.preset;
          clearInspectorHolds();
          const payload = { preset_id: presetId };
          if (presetId === "2_1_woofer_bar") {
            payload.woofer_lp_hz = Number(document.getElementById("woofer-lp-slider").value) || 250;
            payload.swap_2_1 = Boolean(appState && appState.lead && appState.lead.swap_2_1);
          }
          const res = await apiPost("/api/lead/preset", payload);
          if (res !== null) showToast(`Applied room preset`, "success");
        });
      });

      // 2.1 Swap Bar <-> Woofer
      document.getElementById("swap-21-btn").addEventListener("click", async () => {
        const nextSwap = !(appState && appState.lead && appState.lead.swap_2_1);
        const lpHz = Number(document.getElementById("woofer-lp-slider").value) || 250;
        clearInspectorHolds();
        const res = await apiPost("/api/lead/preset", {
          preset_id: "2_1_woofer_bar",
          swap_2_1: nextSwap,
          woofer_lp_hz: lpHz
        });
        if (res !== null) showToast("Swapped Bar ↔ Woofer roles", "success");
      });

      // 2.1 Woofer LP Slider
      const wooferSlider = document.getElementById("woofer-lp-slider");
      bindDragLifecycle(wooferSlider, "woofer-lp");
      wooferSlider.addEventListener("input", () => {
        const hz = Number(wooferSlider.value) || 250;
        document.getElementById("woofer-lp-val").textContent = `${hz} Hz`;
        wooferSlider.setAttribute("aria-valuetext", `${hz} Hz`);
        syncSliderVisual(wooferSlider);
        const swap21 = Boolean(appState && appState.lead && appState.lead.swap_2_1);
        sendWooferLpThrottled(hz, swap21);
      });
      wooferSlider.addEventListener("change", () => {
        const hz = Number(wooferSlider.value) || 250;
        const swap21 = Boolean(appState && appState.lead && appState.lead.swap_2_1);
        sendWooferLpThrottled.flush(hz, swap21);
      });

      // Save custom preset
      document.getElementById("save-preset-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const input = document.getElementById("save-preset-input");
        const name = input.value.trim();
        if (!name) {
          showToast("Enter a name for your custom preset", "error");
          return;
        }
        const res = await apiPost("/api/lead/presets/save", { name });
        if (res !== null) {
          input.value = "";
          showToast(`Saved preset "${name}"`, "success");
        }
      });

      // Inspector: Channel Role pills
      document.querySelectorAll("#role-pills [data-role]").forEach((btn) => {
        btn.addEventListener("click", () => {
          if (!localNodeDraft || !selectedNodeId) return;
          const role = btn.dataset.role;
          markControlHold("role", 700);
          localNodeDraft.dsp.channel_mode = role;
          const curNode =
            appState && appState.lead && Array.isArray(appState.lead.nodes)
              ? appState.lead.nodes.find((n) => n.id === selectedNodeId)
              : null;
          if (curNode) renderSelectedInspector(curNode);
          apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
        });
      });

      // Inspector: Volume slider
      const volSlider = document.getElementById("insp-volume-slider");
      bindDragLifecycle(volSlider, "volume");
      volSlider.addEventListener("input", () => {
        const pct = Math.round(Number(volSlider.value) || 0);
        document.getElementById("insp-volume-val").textContent = `${pct}%`;
        volSlider.setAttribute("aria-valuetext", `${pct} percent`);
        syncSliderVisual(volSlider);
        if (localNodeDraft) {
          localNodeDraft.volume_pct = pct;
          sendVolumeThrottled(selectedNodeId, pct / 100);
        }
      });
      volSlider.addEventListener("change", () => {
        if (localNodeDraft) sendVolumeThrottled.flush(selectedNodeId, localNodeDraft.volume_pct / 100);
      });

      // Inspector: Stereo Width slider
      const widthSlider = document.getElementById("insp-width-slider");
      bindDragLifecycle(widthSlider, "width");
      widthSlider.addEventListener("input", () => {
        const w = Number(widthSlider.value) || 0;
        document.getElementById("insp-width-val").textContent = `${w.toFixed(2)}×`;
        widthSlider.setAttribute("aria-valuetext", `${w.toFixed(2)}x`);
        syncSliderVisual(widthSlider);
        if (localNodeDraft) {
          localNodeDraft.dsp.stereo_width = w;
          sendDspThrottled(selectedNodeId, cloneDsp(localNodeDraft.dsp));
        }
      });
      widthSlider.addEventListener("change", () => {
        if (localNodeDraft) sendDspThrottled.flush(selectedNodeId, cloneDsp(localNodeDraft.dsp));
      });

      // Inspector: Sync Delay slider + nudge buttons
      const delaySlider = document.getElementById("insp-delay-slider");
      bindDragLifecycle(delaySlider, "delay");
      delaySlider.addEventListener("input", () => {
        const ms = Math.round(Number(delaySlider.value) || 0);
        document.getElementById("insp-delay-val").textContent = formatSignedMs(ms);
        delaySlider.setAttribute("aria-valuetext", formatSignedMs(ms));
        syncSliderVisual(delaySlider);
        if (localNodeDraft) {
          localNodeDraft.delay_ms = ms;
          sendDelayThrottled(selectedNodeId, ms);
        }
      });
      delaySlider.addEventListener("change", () => {
        if (localNodeDraft) sendDelayThrottled.flush(selectedNodeId, localNodeDraft.delay_ms);
      });
      delaySlider.addEventListener("dblclick", () => {
        if (!localNodeDraft || !selectedNodeId) return;
        markControlHold("delay", 700);
        localNodeDraft.delay_ms = 0;
        delaySlider.value = "0";
        delaySlider.setAttribute("aria-valuetext", "0 ms");
        syncSliderVisual(delaySlider);
        document.getElementById("insp-delay-val").textContent = "0 ms";
        apiPost("/api/lead/node/delay", { node_id: selectedNodeId, delay_ms: 0 });
      });

      document.querySelectorAll("[data-delay-delta], [data-delay-reset]").forEach((btn) => {
        btn.addEventListener("click", () => {
          if (!localNodeDraft || !selectedNodeId) return;
          const next = btn.dataset.delayReset !== undefined
            ? 0
            : Math.max(-300, Math.min(300, localNodeDraft.delay_ms + Number(btn.dataset.delayDelta)));
          markControlHold("delay", 700);
          localNodeDraft.delay_ms = next;
          delaySlider.value = String(next);
          delaySlider.setAttribute("aria-valuetext", formatSignedMs(next));
          syncSliderVisual(delaySlider);
          document.getElementById("insp-delay-val").textContent = formatSignedMs(next);
          apiPost("/api/lead/node/delay", { node_id: selectedNodeId, delay_ms: next });
        });
      });

      // Inspector: Phase Invert & Limiter switches
      document.getElementById("insp-phase-switch").addEventListener("change", (e) => {
        if (!localNodeDraft || !selectedNodeId) return;
        markControlHold("phase", 700);
        localNodeDraft.dsp.invert_phase = e.target.checked;
        apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
      });

      document.getElementById("insp-limiter-switch").addEventListener("change", (e) => {
        if (!localNodeDraft || !selectedNodeId) return;
        markControlHold("limiter", 700);
        localNodeDraft.dsp.limiter = e.target.checked;
        apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
      });

      // Inspector: High-Pass slider & quick presets
      const hpSlider = document.getElementById("insp-hp-slider");
      bindDragLifecycle(hpSlider, "hp");
      hpSlider.addEventListener("input", () => {
        const hz = hpSliderToHz(hpSlider.value);
        document.getElementById("insp-hp-val").textContent = formatHz(hz);
        hpSlider.setAttribute("aria-valuetext", formatHz(hz));
        syncSliderVisual(hpSlider);
        document.querySelectorAll("#hp-presets [data-hp]").forEach((b) => {
          b.classList.toggle("active-pill", Math.abs(hz - Number(b.dataset.hp)) < 2);
        });
        if (localNodeDraft) {
          localNodeDraft.dsp.hp_hz = hz;
          renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
          sendDspThrottled(selectedNodeId, cloneDsp(localNodeDraft.dsp));
        }
      });
      hpSlider.addEventListener("change", () => {
        if (localNodeDraft) sendDspThrottled.flush(selectedNodeId, cloneDsp(localNodeDraft.dsp));
      });

      document.querySelectorAll("#hp-presets [data-hp]").forEach((btn) => {
        btn.addEventListener("click", () => {
          if (!localNodeDraft || !selectedNodeId) return;
          const hz = Number(btn.dataset.hp) || 0;
          markControlHold("hp", 700);
          localNodeDraft.dsp.hp_hz = hz;
          updateHpVisual(hz);
          renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
          apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
        });
      });

      // Inspector: Low-Pass slider & quick presets
      const lpSlider = document.getElementById("insp-lp-slider");
      bindDragLifecycle(lpSlider, "lp");
      lpSlider.addEventListener("input", () => {
        const hz = lpSliderToHz(lpSlider.value);
        document.getElementById("insp-lp-val").textContent = formatHz(hz);
        lpSlider.setAttribute("aria-valuetext", formatHz(hz));
        syncSliderVisual(lpSlider);
        document.querySelectorAll("#lp-presets [data-lp]").forEach((b) => {
          b.classList.toggle("active-amber", Math.abs(hz - Number(b.dataset.lp)) < 2);
        });
        if (localNodeDraft) {
          localNodeDraft.dsp.lp_hz = hz;
          renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
          sendDspThrottled(selectedNodeId, cloneDsp(localNodeDraft.dsp));
        }
      });
      lpSlider.addEventListener("change", () => {
        if (localNodeDraft) sendDspThrottled.flush(selectedNodeId, cloneDsp(localNodeDraft.dsp));
      });

      document.querySelectorAll("#lp-presets [data-lp]").forEach((btn) => {
        btn.addEventListener("click", () => {
          if (!localNodeDraft || !selectedNodeId) return;
          const hz = Number(btn.dataset.lp) || 0;
          markControlHold("lp", 700);
          localNodeDraft.dsp.lp_hz = hz;
          updateLpVisual(hz);
          renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
          apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
        });
      });

      // Inspector: Flat EQ reset
      document.getElementById("eq-flat-btn").addEventListener("click", () => {
        if (!localNodeDraft || !selectedNodeId) return;
        localNodeDraft.dsp.eq_gains_db = new Array(10).fill(0);
        for (let i = 0; i < 10; i++) {
          markControlHold(`eq-${i}`, 700);
          updateEqRowVisual(i, 0);
        }
        renderDspCurve(document.getElementById("lead-dsp-svg"), localNodeDraft.dsp);
        apiPost("/api/lead/node/dsp", { node_id: selectedNodeId, dsp: cloneDsp(localNodeDraft.dsp) });
      });
    }

    // =========================================================================
    // Polling Loop (Serialized so requests never pile up)
    // =========================================================================
    async function pollState() {
      if (pollInFlight) return;
      pollInFlight = true;
      const dot = document.getElementById("backend-status-dot");
      try {
        const res = await fetch("/api/state", { cache: "no-store" });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const state = await res.json();
        appState = state;
        dot.classList.remove("offline");
        dot.title = "Connected to local SyncMesh engine";

        renderHeader(state);
        if (state.mode === "lead") {
          renderLeadView(state);
        } else {
          renderFollowView(state);
        }
      } catch (_) {
        dot.classList.add("offline");
        dot.title = "Waiting for local SyncMesh engine…";
      } finally {
        pollInFlight = false;
        const interval = document.hidden ? 1000 : 350;
        clearTimeout(pollTimer);
        pollTimer = setTimeout(pollState, interval);
      }
    }

    function scheduleImmediatePoll() {
      clearTimeout(pollTimer);
      pollTimer = setTimeout(pollState, 40);
    }

    // =========================================================================
    // Boot
    // =========================================================================
    initSwitches();
    buildEqDom();
    document.querySelectorAll('input[type="range"]').forEach(syncSliderVisual);
    bindEvents();
    document.addEventListener("visibilitychange", () => {
      if (!document.hidden) scheduleImmediatePoll();
    });
    pollState();
  })();
  </script>
</body>
</html>
"""


class _SyncMeshHTTPServer(ThreadingHTTPServer):
    """Multi-threaded local HTTP server bound to a SyncMesh controller."""

    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address, handler_cls, controller: Any) -> None:
        self.controller = controller
        super().__init__(server_address, handler_cls)


class _SyncMeshRequestHandler(BaseHTTPRequestHandler):
    """Serves the offline single-page Studio Web UI and JSON REST endpoints."""

    def log_message(self, format: str, *args: Any) -> None:
        logger.debug("%s - %s", self.address_string(), format % args)

    def _send_bytes(
        self,
        status: int,
        content_type: str,
        body: bytes,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> None:
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if extra_headers:
                for key, val in extra_headers.items():
                    self.send_header(key, val)
            self.end_headers()
            if body:
                self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass

    def _send_json(self, status: int, payload: Any) -> None:
        raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        self._send_bytes(status, "application/json; charset=utf-8", raw)

    def _read_json_body(self) -> Dict[str, Any]:
        length_header = self.headers.get("Content-Length")
        if not length_header:
            return {}
        try:
            length = int(length_header)
        except ValueError as exc:
            raise ValueError("Invalid Content-Length header") from exc
        if length <= 0:
            return {}
        if length > _MAX_BODY_BYTES:
            raise ValueError("Request body too large")
        raw = self.rfile.read(length)
        if not raw.strip():
            return {}
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ValueError(f"Invalid JSON payload: {exc}") from exc
        if not isinstance(data, dict):
            raise ValueError("JSON body must be an object")
        return data

    def do_GET(self) -> None:
        path = urllib.parse.urlsplit(self.path).path
        controller = self.server.controller  # type: ignore[attr-defined]

        if path in ("/", "/index.html"):
            self._send_bytes(
                HTTPStatus.OK,
                "text/html; charset=utf-8",
                _HTML_PAGE.encode("utf-8"),
            )
            return

        if path == "/favicon.ico":
            import os
            ico_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "syncmesh.ico")
            if os.path.isfile(ico_path):
                with open(ico_path, "rb") as fh:
                    self._send_bytes(HTTPStatus.OK, "image/x-icon", fh.read())
            else:
                self._send_bytes(HTTPStatus.NO_CONTENT, "image/x-icon", b"")
            return

        if path == "/api/state":
            try:
                state = controller.get_state()
                self._send_json(HTTPStatus.OK, state)
            except Exception as exc:
                logger.exception("GET /api/state failed")
                self._send_json(
                    HTTPStatus.INTERNAL_SERVER_ERROR,
                    {"ok": False, "error": str(exc)},
                )
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found"})

    def do_POST(self) -> None:
        path = urllib.parse.urlsplit(self.path).path
        controller = self.server.controller  # type: ignore[attr-defined]

        try:
            data = self._read_json_body()
            result = self._dispatch_post(path, data, controller)
            if result is _NOT_FOUND:
                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found"})
                return
            self._send_json(HTTPStatus.OK, {"ok": True} if result is None else result)
        except (ValueError, KeyError, TypeError, FileNotFoundError) as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
        except Exception as exc:
            logger.exception("POST %s failed", path)
            self._send_json(
                HTTPStatus.INTERNAL_SERVER_ERROR,
                {"ok": False, "error": str(exc)},
            )

    def _dispatch_post(
        self,
        path: str,
        data: Dict[str, Any],
        controller: Any,
    ) -> Optional[Any]:
        if path == "/api/mode":
            mode = str(data.get("mode", "")).strip().lower()
            if mode not in ("follow", "lead"):
                raise ValueError("mode must be 'follow' or 'lead'")
            return controller.set_mode(mode)

        if path == "/api/device-name":
            name = str(data.get("name", "")).strip()
            if not name:
                raise ValueError("name is required")
            return controller.set_device_name(name)

        if path == "/api/output-device":
            raw_id = data.get("device_id")
            if raw_id is None or raw_id == "":
                device_id: Optional[int] = None
            else:
                device_id = int(raw_id)
            return controller.set_output_device(device_id)

        if path == "/api/refresh-devices":
            return controller.refresh_devices()

        if path == "/api/follow/connect":
            ip = str(data.get("ip", "")).strip()
            if not ip:
                raise ValueError("ip is required")
            raw_port = data.get("tcp_port", 47471)
            tcp_port = 47471 if raw_port is None else int(raw_port)
            return controller.connect_leader(ip, tcp_port=tcp_port)

        if path == "/api/follow/disconnect":
            return controller.disconnect_leader()

        if path == "/api/lead/source":
            src_type = str(data.get("type", "")).strip().lower()
            if src_type == "test_tone":
                return controller.set_source_test_tone()
            if src_type == "file":
                file_path = str(data.get("path", "")).strip()
                if not file_path:
                    raise ValueError("path is required for file source")
                return controller.set_source_file(file_path)
            raise ValueError("type must be 'test_tone' or 'file'")

        if path == "/api/lead/playback":
            if "playing" not in data:
                raise ValueError("playing boolean is required")
            return controller.set_playing(bool(data["playing"]))

        if path == "/api/lead/node/dsp":
            node_id = str(data.get("node_id", "")).strip()
            if not node_id:
                raise ValueError("node_id is required")
            dsp = data.get("dsp")
            if not isinstance(dsp, dict):
                raise ValueError("dsp must be a JSON object")
            return controller.update_node_dsp(node_id, dsp)

        if path == "/api/lead/node/delay":
            node_id = str(data.get("node_id", "")).strip()
            if not node_id:
                raise ValueError("node_id is required")
            if "delay_ms" not in data:
                raise ValueError("delay_ms is required")
            return controller.update_node_delay(node_id, float(data["delay_ms"]))

        if path == "/api/lead/node/volume":
            node_id = str(data.get("node_id", "")).strip()
            if not node_id:
                raise ValueError("node_id is required")
            if "volume" not in data:
                raise ValueError("volume is required")
            return controller.update_node_volume(node_id, float(data["volume"]))

        if path == "/api/lead/preset":
            preset_id = str(data.get("preset_id", "")).strip()
            if not preset_id:
                raise ValueError("preset_id is required")
            swap_2_1 = None if data.get("swap_2_1") is None else bool(data["swap_2_1"])
            woofer_lp_hz = (
                None
                if data.get("woofer_lp_hz") is None
                else float(data["woofer_lp_hz"])
            )
            return controller.apply_preset(
                preset_id,
                swap_2_1=swap_2_1,
                woofer_lp_hz=woofer_lp_hz,
            )

        if path == "/api/lead/presets/save":
            name = str(data.get("name", "")).strip()
            if not name:
                raise ValueError("name is required")
            return controller.save_custom_preset(name)

        if path == "/api/lead/presets/delete":
            name = str(data.get("name", "")).strip()
            if not name:
                raise ValueError("name is required")
            return controller.delete_custom_preset(name)

        return _NOT_FOUND


def start_web_server(
    controller: Any,
    host: str = "127.0.0.1",
    port: int = 8765,
) -> ThreadingHTTPServer:
    """Bind and start the SyncMesh local web UI server in a daemon thread.

    Returns the running ``ThreadingHTTPServer`` instance so the caller can
    shut it down cleanly via ``server.shutdown()`` and ``server.server_close()``.
    """
    server = _SyncMeshHTTPServer((host, port), _SyncMeshRequestHandler, controller)
    thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.2},
        name="syncmesh-web-ui",
        daemon=True,
    )
    thread.start()
    return server
