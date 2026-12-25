# Estimate carbs from a meal photo

Open a **new, empty Food entry** and choose **Estimate carbs from a photo**. Select **Gemini Nano**, **Gemma 4 E2B** or **ChatGPT** under **Model**. Select ChatGPT to reveal **Continue with ChatGPT** before or after choosing a photo. Gemini Nano needs no sign-in. Choose a photo from the gallery or open the camera. The manual shutter works even when automatic analysis is unavailable.

## Using the camera

With a local model selected, hold the phone steady with the food in focus. The app looks for 350 ms of stability, compares the sharpness of three frames and analyzes one locally. Tap the result to inspect it. For a second view, tilt by at least 23 degrees and hold still again. The old result stays visible while the app refines it using both views. There is a 3.5 second cooldown and a limit of two automatic frames. Autofocus, motion sensors and the camera's supported stream combinations determine whether automatic capture works.

With ChatGPT selected, use the manual shutter. Review the photo and tap **Send photo to ChatGPT** to share it.

## Providers and privacy

- **Gemini Nano** runs via [ML Kit prompts](https://developers.google.com/ml-kit/genai/prompt/android) on compatible devices. The app runs the prompt client in the separate `:ml` process and validates the returned ingredient JSON before using it. If a download is required, use the manual shutter or gallery and tap the download action. Failure never sends the photo elsewhere.
- **Gemma 4 E2B** is an optional [2.48 GB download from Hugging Face](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/tree/c6a1202a829ddd234650c1adaebfa7215c935c8b). The app checks the size and SHA-256 before installing the weights in private storage. The delete button next to the model removes the downloaded weights after confirmation. Select Gemma before opening the camera to warm the GPU runtime. It requires a compatible 64-bit Android device and GPU. [LiteRT-LM](https://ai.google.dev/edge/litert-lm/android) runs in the separate `:ml` process, released when the session ends. There is no CPU fallback.
- **ChatGPT** requires an eligible plan and [authorization for plan usage](https://developers.openai.com/siwc/token-sharing-open-source/sign-in). Return to the app after the browser callback. Sign-in sends no photo. **Send photo to ChatGPT** uses the first listed compatible model and the plan allowance. The request contains a resized JPEG without the original metadata and a fixed prompt including the device language. No journal history or glucose data is included. See [OpenAI privacy](https://openai.com/policies/privacy-policy/).
- The access token is memory-only. Sign in again after expiry or app process restart, including after a crash. The app keeps a host ID, public registration ID and hash of the verified subject outside backups. Local sign-out forgets the registration. Manage external grants in ChatGPT settings.
- A browser callback can succeed even if ChatGPT later refuses the token exchange. JugglucoNG keeps the issued client ID for the next manual sign-in and never retries the code. A pending ID alone cannot authorize a photo. For HTTP 403, check account permissions and whether the browser and app use the same network. For HTTP 429, wait before signing in again. The app honors the token server’s `Retry-After` delay.

## Reviewing a meal

Nano and Gemma identify ingredients, preparation, vessel and portion weights. Kotlin calculates available carbohydrate, protein, fat and fibre using the [offline catalog](meal-catalog.md). ChatGPT also provides its own estimated range. Editing ingredients removes that range. A missing match or invalid weight hides the combined catalog estimate.

The photo thumbnail opens a zoomable preview. Tap an ingredient to review its food record and source, search for a different match, change grams or remove it. You can also add a missing ingredient. **Add a detail** accepts text or, where available, on-device speech after microphone permission. A matching dry pasta or white rice quantity such as “60 g uncooked pasta” updates the reference and weight directly. Other corrections use local text-only inference on the ingredient list, with Nano for ChatGPT results. Check the changes and edit manually if the local model cannot apply the hint.

Weights, matches and macros can be wrong, especially with hidden ingredients, mixed dishes or unclear portions. Do not dose from the estimate. Independently verify the food and enter your own total in **Verified carbs (g)**. An ingredient edit clears the verified field. Confirming transfers only the entered value to the normal editor, where existing dose assistance may apply. Saving remains a separate action. The app does not store a photo or model response with the entry. Camera capture keeps the image in memory.

## Checks on a phone

Use a non-sensitive test image. Check cancellation, permission denial, an unsupported device, a disconnected network, declined ChatGPT plan access, and a non-food image. Confirm the editor stays unchanged until you explicitly enter and confirm your own amount. Compare the same weighed meals on available providers, recording missed foods, portion error and carb ranges separately. Check the second angle, GPU availability, memory use, time to first estimate and teardown on the target device. Synthetic tests do not establish estimation accuracy.
