# Phone Bridge 0.9 request routes

| Action | On the phone | Through MCP |
|---|---|---|
| Status | Local model | `device_status` |
| Timer | Allowed Clock, 1 to 60 minutes | `set_timer` with integer argument `minutes` |
| Route | Allowed Google Maps | `navigate` with coordinates |
| Open the stopwatch tab | Allowed AOSP Clock and separately enabled service | Through local_task with separate Clock access |
| One text task | Microphone or keyboard | `local_task` with argument `text`, if the model is ready and access is granted |
| Available app actions | Android catalog | `list_intents` and `call_intent` |
| Scenario | Sequence of steps on the phone | `run_scenario`, up to 12 steps in 120 seconds |
| Test stream | Only on user request, for 10 seconds | Not available |

~~~mermaid
flowchart TD
  V[Microphone] --> S[Android system recognition]
  S --> L[Local model]
  K[Keyboard] --> L
  C[MCP client] --> G[Worker and Durable Object]
  G -->|Outgoing phone WSS connection| P[Client rights check on the phone]
  P -->|local_task| L
  P -->|In + app name| T[Screen permission check]
  S --> T
  K --> T
  T --> M[Active app elements]
  M --> D[Direct choice or local model]
  D --> F[Recheck and action]
  F -->|Next requested step| M
  P -->|Ready arguments| E[Rights and parameter check in Kotlin]
  L -->|One sentence| E
  E --> A[Allowed Android action]
~~~

In **Apps**, the owner turns on Accessibility and selects apps. For the command `In Clock, show the Timer tab`, the model makes a plan, selects an action and checks the result. The limit for one screen task is 12 actions. The external agent gets the status, the time and a verification flag. Screen text stays on the phone.

For an app with **Show screen to agents** on, a connected agent has two ways. `local_task` gives the whole task to the phone's model: no screen contents leave the phone. `view_screen` and `act_on_screen` let the agent look and decide itself: better for tasks that need knowledge, translation or its own text, slower per step, and the contents go to the agent. Order of local models for a screen task: Laya, Gemma, Gemini Nano.

In **Agents**, the user checks the code and limits the access of a specific agent. By default, the agent can also use apps that the owner allows in the future. For a fixed list, turn off shared access when you connect. After the tab is closed, AgentLink keeps the connection. To disconnect it, use the **Disconnect** button in the notification.

In **Agents → Request history**, you can find the last 50 requests by ID. If there was no connection to the client, the record may be missing on the phone. With `delivery: unknown`, check the result on the phone before you retry.

For the phrase «Поставь таймер на пять минут» (Set a timer for five minutes), Android returns the recognized text. The local model selects set_timer. Kotlin checks the duration against the phrase and calls ACTION_SET_TIMER for the approved Clock. A direct MCP call with minutes=5 skips the model. Both paths use the same executor. The response `launched` confirms that Android received the request.

The Android voice provider can use the network. Bridge requests offline mode, does not store audio and does not send voice requests to MCP. Drive mode enlarges the controls. Driving, Android Auto and voice interfaces of external agents are not verified.

[Architecture](architecture.md) · [Protocol](protocol.md) · [Results](feasibility.md) · [Threat model](threat-model.md)
