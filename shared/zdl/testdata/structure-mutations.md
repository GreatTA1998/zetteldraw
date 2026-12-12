# Structure mutations

Cloud and the notebook app change a Ready log the same way.

- Delete appends `OP_TEAR` kind `TEAR_DELETE` with the slice index and the new ids minted for stroke pieces that cross the page. The previous bytes stay. Undo restores those previous bytes.
- Reorder tears the page on the same paper, closes the gap, inserts the page at its new index, and rewrites the log as the compact form (header slices and one append per live stroke). No tear record remains.
- Move installs the torn page on the destination and compacts the destination. The source keeps its history and appends the same delete tear. Destination is written before the source loses the page.
- Notebook place updates parent and position. It does not rewrite a notebook log.

Golden page vectors in `structure-vectors.json` are the expected page order and stroke ownership after those mutations. Both the TypeScript codec and the Java `NotebookPaper` path run them.
