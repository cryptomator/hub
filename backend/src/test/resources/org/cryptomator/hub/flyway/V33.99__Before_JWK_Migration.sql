-- noinspection SqlNoDataSourceInspectionForFile

-- Public keys as they were stored up to V33: base64-encoded SubjectPublicKeyInfos. V34__Keys_As_JWK converts them to JWKs, which is tested by V34__Keys_As_JWKIT.
-- Other tests should not rely on this data.

INSERT INTO "authority" ("id", "type", "name")
VALUES
	('v34_user1', 'USER', 'V34 User 1'),
	('v34_user2', 'USER', 'V34 User 2'),
	('v34_user3', 'USER', 'V34 User 3'),
	('v34_user4', 'USER', 'V34 User 4');

INSERT INTO "user_details" ("id", "ecdh_publickey", "ecdsa_publickey", "privatekeys", "setupcode")
VALUES
	-- both keys present:
	('v34_user1', 'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEx2q3pSQNZIcHe00UGkG3fgXgWh2elFL/AYN1219i28xJjOAxzO1IveWrzyv0yM+OVuxJrC1tjQN/YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4',
	              'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEDYRPlVX8U34BW0bTki/K7LWtNVbX2ELHidsjYcQZwGcf+fAAl6WM8X8UTuaZYfDBo9utizdwSYVGSaOvIsNIojchCJISyCGIGrjN+JF50Vp74T9EMCBqPuMTQv1s7gNJ',
	              'private_v34_1', 'setup_v34_1'),
	-- set up before Hub 1.4.0, hence no signing key; the y coordinate of the encryption key starts with a zero byte:
	('v34_user2', 'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEpB/Ux2sEYfOSox4pC/fTvLBTxrppvBj2oJ9MHvDr+4PSuqS0ZlBueoWJzbTx3GziAApr8QdgPf9eOca6FiQD+bOXG/Uf7uKFQjOVLjpv0OMOTSearu1JJpqqV2CzZXdJ',
	              NULL,
	              'private_v34_2', 'setup_v34_2'),
	-- encryption key is not a key at all:
	('v34_user3', 'bm90IGEga2V5',
	              'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEDYRPlVX8U34BW0bTki/K7LWtNVbX2ELHidsjYcQZwGcf+fAAl6WM8X8UTuaZYfDBo9utizdwSYVGSaOvIsNIojchCJISyCGIGrjN+JF50Vp74T9EMCBqPuMTQv1s7gNJ',
	              'private_v34_3', 'setup_v34_3'),
	-- signing key is a P-256 key:
	('v34_user4', 'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEx2q3pSQNZIcHe00UGkG3fgXgWh2elFL/AYN1219i28xJjOAxzO1IveWrzyv0yM+OVuxJrC1tjQN/YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4',
	              'MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEgnT4FRLRTryx2z3q9KYYEcYPktdSAJhqOGyqVejSCub1VODlCafL4C+7uphxlVzp5kfSK6cVg+yH9CGeTN1QKA==',
	              'private_v34_4', 'setup_v34_4');

INSERT INTO "device" ("id", "owner_id", "name", "type", "publickey", "creation_time", "user_privatekeys")
VALUES
	('v34_device1', 'v34_user1', 'V34 Device 1', 'DESKTOP', 'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEpB/Ux2sEYfOSox4pC/fTvLBTxrppvBj2oJ9MHvDr+4PSuqS0ZlBueoWJzbTx3GziAApr8QdgPf9eOca6FiQD+bOXG/Uf7uKFQjOVLjpv0OMOTSearu1JJpqqV2CzZXdJ', '2020-02-20 20:20:20', 'jwe.jwe.jwe.v34_user1.v34_device1'),
	-- not a key at all:
	('v34_device2', 'v34_user1', 'V34 Device 2', 'DESKTOP', 'bm90IGEga2V5', '2020-02-20 20:20:20', 'jwe.jwe.jwe.v34_user1.v34_device2');
