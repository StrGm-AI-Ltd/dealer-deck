-- A profile's name goes unchanged into DEALER's placement headers and comment (D431). So it holds only letters, digits
-- and . _ : / -, starts with a letter or a digit, and has at most 128 characters (D432, #556). Adding the check scans
-- the existing rows, so a deployment with a name in another form fails here, before DECK serves anything.
ALTER TABLE deck.model_profile
    ADD CONSTRAINT model_profile_name_has_placement_form CHECK (name ~ '^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$');
