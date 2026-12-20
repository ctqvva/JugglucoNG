# Estimate carbs from a meal photo

Open a **new, empty Food entry** and choose **Estimate carbs from a photo**. You can sign in with **Continue with ChatGPT** before or after choosing a photo. Gemini Nano needs no sign-in. Take a picture or select one, then check the preview before starting the analysis.

- **Gemini Nano** runs via [ML Kit on supported devices](https://developers.google.com/ml-kit/genai). Model download requires a separate tap. Failure never sends the photo elsewhere.
- **ChatGPT** requires an eligible plan and [authorization for plan usage](https://developers.openai.com/siwc/token-sharing-open-source/sign-in). Return to the app after the browser callback. Sign-in sends no photo. **Send photo to ChatGPT** uses the first listed compatible model and the plan allowance. The request contains a resized JPEG without the original metadata and a fixed prompt including the device language. No journal history or glucose data is included. See [OpenAI privacy](https://openai.com/policies/privacy-policy/).
- The access token is memory-only. Sign in again after expiry or app restart. The app keeps a host ID, public registration ID and hash of the verified subject outside backups. Local sign-out forgets the registration. Manage external grants in ChatGPT settings.
- A browser callback can succeed even if ChatGPT later refuses the token exchange. JugglucoNG keeps the issued client ID for the next manual sign-in and never retries the code. A pending ID alone cannot authorize a photo. For HTTP 403, check account permissions and whether the browser and app use the same network. For HTTP 429, wait before signing in again. The app honors the token server’s `Retry-After` delay.

The model proposes food names, estimated weights and carb ranges. These can be wrong, especially with hidden ingredients, mixed dishes or unclear portions. Independently verify the food and enter your own total in grams. Confirming transfers only this value to the normal editor, where existing dose assistance may apply. Saving remains a separate action. The app does not store a photo or model response with the entry. Camera capture uses an in-app preview and keeps the image in memory.

## Checks on a phone

Use a non-sensitive test image. Check cancellation, permission denial, an unsupported device, a disconnected network, declined ChatGPT plan access, and a non-food image. Confirm the editor stays unchanged until you explicitly enter and confirm your own amount. Compare the same weighed meals on both providers, recording missed foods, portion error and carb ranges separately. Synthetic tests do not establish estimation accuracy.
