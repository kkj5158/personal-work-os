"use client";

import { createContext, useContext } from "react";
import type { LogScope } from "./api";

export const LogScopeContext = createContext<LogScope>("blog");
export const useLogScope = () => useContext(LogScopeContext);
