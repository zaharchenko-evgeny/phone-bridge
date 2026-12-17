# Voice scenarios in the car

This is the next planned check. None of the scenarios below is implemented. Control from ChatGPT Voice or Android Auto through Bridge is not confirmed. Run the first trials in a parking lot. Check speech recognition, action selection, permission, execution and the observed result as separate steps.

## What the driver asks for

| Request | Access and sequence | Success criterion |
|---|---|---|
| Continue an audiobook in Yandex Books | Allow resume only in this app. Find its media session and check play support and state. If there is no session, check the "Continue" screen on a test account. | The correct book plays from the saved position. No other media session starts. If the match is ambiguous, do not start anything. |
| Play a podcast in YouTube Music | Clarify whether the German language or the title is meant. Allow search and playback. Check search support through the media session, then check whether the search field and the episode card can be found through the interface tree. | The app, the selected episode and the playback state are confirmed. No subscriptions or library changes. |
| Collect the favorite songs of Bring Me The Horizon | First clarify the criterion for favorite songs, for example explicit likes. Give separate rights to read likes, to play, and to save a private playlist. Filter by artist, remove duplicates, and check availability in YouTube Music. | The queue can be listened to without writing to the library. After the allowed save, check the contents and privacy. On a repeat request, do not create a duplicate automatically. |
| To the fair in Salzburg through a café | Identify the specific fair and date. Get the start from permission or from the request. Choose a main parking place and a backup, check entry and exit hours and restrictions, and the walking route. Find cafés along the route, considering rating, number of reviews and detour. Recalculate arrival at the café and at the parking place including the stop. | The café is open for the whole visit by local schedule. Unknown hours are marked clearly. Do not promise a free space without current data. Pass a route with a stop only if the client supports it. The current navigate accepts one point. |

## A separate experiment with the interface

Keep the main Bridge without Accessibility. The candidate for testing is a separate local build with a service that the user enables explicitly. Start with a test player, then check real apps. Android access to notifications, used to detect media sessions, and accessibility access are two different broad system permissions. Request only what the specific experiment needs.

Store on the phone the rules for a confirmed agent, app and action. The default is to deny. Separate pausing access, revoking a permission and deleting the pairing. Granularity inside the service is enforced by its code. Android does not guarantee this isolation for a third-party service.

First test: open search in an allowed test app, enter the podcast title in the marked field, select the only match and check that playback starts. The agent request contains only the title and the content type. The executor uses predefined transitions. For each step, it checks again the active window, the package, the allowed element, the permission and the result. The external agent cannot access the screen tree, arbitrary taps or free input outside the search field.

Negative tests: another app gets focus, a payment or sign-in window appears, a system dialog appears, the phone is locked, the match is ambiguous, the element is missing, or the right is revoked between steps. In all cases, stop without tapping coordinates. While the car is moving, do not ask the driver to read the screen or confirm by touch. If there is no safe allowed path, postpone the task until the car stops, without automatic resume.

## Basis and limits

- [Yandex Books in the car](https://yandex.ru/support/books/ru/login) and [Android MediaSessionManager](https://developer.android.com/reference/android/media/session/MediaSessionManager.html). Android Auto support does not guarantee external access to the last book.
- [YouTube Data API](https://developers.google.com/youtube/v3/docs/videos/list) and [playlist visibility in YouTube Music](https://support.google.com/youtubemusic/answer/7205933). YouTube likes require OAuth. Check the match with the music library on a specific account.
- [Search along route](https://developers.google.com/maps/documentation/places/web-service/search-along-route), [opening hours](https://developers.google.com/maps/documentation/places/web-service/reference/rest/v1/places) and [Places billing](https://developers.google.com/maps/documentation/places/web-service/usage-and-billing/). Billed services are not connected.
- [Android accessibility node actions](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo.AccessibilityAction) and [Google Play policy](https://support.google.com/googleplay/android-developer/answer/10964491). A scenario with predefined actions needs a separate check of the publication rules. Autonomous planning and execution through Accessibility is limited for a general assistant by Play policy.
