-- Archive is a view/filter flag on the notebook row, not a magic parent.
-- Null parent stays the SoT nest; UI hides archived from the default hierarchy
-- and shows them in Archive (orphan under a live parent reads as a root leaf).

ALTER TABLE notebooks ADD COLUMN archived boolean NOT NULL DEFAULT false;
