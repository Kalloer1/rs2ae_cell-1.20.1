import zipfile
z = zipfile.ZipFile(r'D:/github/rs2ae_cell-1.20.1/build/libs/rs2ae_cell-1.0.0-1.20.1.jar')
data = z.read('META-INF/mods.toml').decode('utf-8')
print('=== expanded META-INF/mods.toml ===')
print(data)
print('=== full jar entry list ===')
for n in sorted(z.namelist()):
    print(' ', n)

