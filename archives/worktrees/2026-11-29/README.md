# İz çalışma kopyaları arşivi · 29 Kasım 2026

Bu kayıt, dokuz eski çalışma kopyasının kaynaklarını kurtarmak içindir. Ana dalın arşiv için kullanılan ucu `710c2212ec0272dd5b223b0bf8bf78409f50fa22`. Eski sürüm belgeleri, sentetik Android testi ve GPX çalışma kopyasındaki bir Kotlin dosyası üç Git yaması olarak saklanır. Geri kalan değişikliklerin içerikleri ana dalın tam geçmişindeki Git blob’larından alınır.

## Kaynak ağacını geri kurma

1. Deponun ana dalını tam geçmişle klonlayın. Kurtarmayı ayrı bir Git indeksiyle (`GIT_INDEX_FILE`) veya ayrı bir çalışma kopyasında yürütün.
2. [Kurtarma listesinden](recovery.json) çalışma kopyasını seçip `mainMergeBase` değerini `git read-tree` ile indekse okuyun.
3. `patch` alanı varsa ilgili yamayı `git apply --cached` ile bu indekse uygulayın. Diğer değişiklikleri `changes` listesindeki `after.mode` ve `after.oid` değerleriyle `git update-index --index-info` üzerinden yazın. Biçim `<mode> <oid><TAB><path>` olup `000000` modu bir silmeyi belirtir. `git write-tree` çıktısını `oldTree` ile karşılaştırın.
4. GPX çalışma kopyasının kaydedilmemiş kaynakları için yukarıdaki adımlar tamamlanınca `workingPatch` yamasını uygulayın. Ardından `workingChanges` listesindeki on yolun kimlik ve modlarını indekse yazın. `workingSourcesTree` ek kaynakları da içeren karşılaştırma kimliğidir. Eski çalışma kopyasında `?` işaretli dosyalar henüz Git tarafından izlenmiyordu.

Listedeki `oldHead` eski commit’i tanımlar. Kurtarma, eski commit nesnesi ve commit zinciri yerelde bulunmadığında da kaynak ağacını geri getirir. Dokuz ağacın tamamı ve ana dal geçmişinde eksik altı blob, sığ olmayan bağımsız bir klonda SHA ile doğrulandı. GPX çalışma kopyasındaki dört düzenlenmiş ve altı ek kaynağın Git blob kimliği ayrı kayıtlıdır.
