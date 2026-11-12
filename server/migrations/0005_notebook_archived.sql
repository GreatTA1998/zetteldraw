-- Archive view/filter flag (not a magic parent). SoT parent_id unchanged.

ALTER TABLE notebooks ADD COLUMN archived boolean NOT NULL DEFAULT false;
