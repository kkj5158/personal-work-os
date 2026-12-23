"use client";

import { createContext, useContext } from "react";
import type { LogScope } from "./api";
import type { Source } from "./photoLibrary";

export const LogScopeContext = createContext<LogScope>("blog");
export const useLogScope = () => useContext(LogScopeContext);
export const LogPhotoSourceContext = createContext<Source>("daily");
