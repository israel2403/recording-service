-- Provisional categories. The owner still has to confirm this list.
INSERT INTO recording_service.categories (code, label_es, sort_order) VALUES
  ('naturaleza', 'Naturaleza', 1), ('familia', 'Familia', 2),
  ('cuerpo', 'Cuerpo humano', 3), ('comida', 'Comida', 4),
  ('saludos', 'Saludos', 5), ('numeros', 'Números', 6), ('otros', 'Otros', 7);

-- Provisional variants. The owner still has to confirm this list.
INSERT INTO recording_service.variants (code, label_es, region, sort_order) VALUES
  ('zongolica-ver', 'Zongolica', 'Veracruz', 1),
  ('huasteca-hgo', 'Huasteca', 'Hidalgo', 2),
  ('sierra-pue', 'Sierra Norte', 'Puebla', 3),
  ('otra', 'Otra variante', NULL, 4);
