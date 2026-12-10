import "@fontsource-variable/inter-tight/wght.css";
import "@fontsource-variable/inter/wght.css";
import "@fontsource-variable/jetbrains-mono/wght.css";
import "./styles/tokens.css";
import "./styles/main.css";

import { start } from "./app";
import { API_URL } from "./config";

start(document, { baseUrl: API_URL });
