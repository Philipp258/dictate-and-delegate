The OpenRouter error that kept coming while "MAI at pauses" writes.

- **"send word: OpenRouter has set your credit aside for other requests that are still running":** at a pause the computer asks OpenRouter twice in a row, once for the text and once to listen for "over". With little credit, OpenRouter refuses the second while the first is being settled. The app gave up at once and showed the error; an "over" the live text had missed then didn't send. Now it asks again after 0.7, 1.5 and 2.5 seconds, unless somebody speaks in between. If all are refused, or only a noise came in between, you see the error.
- **The text itself** is asked for again the same way, before the connection counts as broken.

**Known**
- An "over" that has to be asked for again sends later, by up to about 5 seconds.
- Not tried in a real call yet.
