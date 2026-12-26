package org.yanhuang.plugins.intellij.exportjar.utils;

import com.google.gson.Gson;
import com.intellij.compiler.CompilerConfiguration;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.LangDataKeys;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.compiler.CompilerManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileVisitor;
import com.intellij.psi.JavaDirectoryService;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiManager;
import com.intellij.util.TimeoutUtil;
import com.intellij.util.ui.EDT;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.org.objectweb.asm.Attribute;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

public class CommonUtils {

    private static int versionOpcodes;

    static {
        try {
            final Field apiVersion = Opcodes.class.getField("API_VERSION");
            versionOpcodes = (int) apiVersion.get(null);
        } catch (Exception e) {
            versionOpcodes = Opcodes.API_VERSION;
        }
    }

    public static String toJson(Object obj) {
        return new Gson().toJson(obj);
    }

    public static <T> T fromJson(String json, Class<T> cls) {
        return new Gson().fromJson(json, cls);
    }


    /**
     * collect recursively all files (filter by isValidExport) of root dir and it's descendants.
     * @param project project file in
     * @param collected saved collected files
     * @param parentVf root dir
     */
    public static void collectExportFilesNest(Project project, Set<VirtualFile> collected, VirtualFile parentVf) {
        if (parentVf == null || !parentVf.isValid()) {
            return;
        }
        // resolve services once instead of per file (a selected module root may contain hundreds of thousands files)
        final ProjectFileIndex projectFileIndex = ProjectRootManager.getInstance(project).getFileIndex();
        final CompilerManager compilerManager = CompilerManager.getInstance(project);
        final CompilerConfiguration compilerConfiguration = CompilerConfiguration.getInstance(project);
        collectExportFilesNest(project, collected, parentVf, projectFileIndex, compilerManager, compilerConfiguration);
    }

    private static void collectExportFilesNest(Project project, Set<VirtualFile> collected, VirtualFile virtualFile,
                                               ProjectFileIndex projectFileIndex, CompilerManager compilerManager,
                                               CompilerConfiguration compilerConfiguration) {
        ProgressManager.checkCanceled();
        if (!virtualFile.isValid() || !virtualFile.isInLocalFileSystem()) {
            return;
        }
        if (virtualFile.isDirectory()) {
            // prune excluded directories and directories outside content roots (build outputs, generated files, etc.)
            if (!projectFileIndex.isInContent(virtualFile) || projectFileIndex.isExcluded(virtualFile)) {
                return;
            }
            final VirtualFile[] children = virtualFile.getChildren();
            for (VirtualFile child : children) {
                if (child.isDirectory()) {
                    // skip hidden directories such as .git/.idea: they never contain exportable source files
                    if (child.getName().startsWith(".")) {
                        continue;
                    }
                    collectExportFilesNest(project, collected, child, projectFileIndex, compilerManager,
                            compilerConfiguration);
                } else if (isValidExport(project, child, projectFileIndex, compilerManager, compilerConfiguration)) {
                    collected.add(child);
                }
            }
        } else if (isValidExport(project, virtualFile, projectFileIndex, compilerManager, compilerConfiguration)) {
            collected.add(virtualFile);
        }
    }

    /**
     * Recursively collects all files (not filter) under the given directory.
     *
     * @param parentVf the directory to start the search from.
     * @return a collection of VirtualFiles representing all files under the directory. If parentVf is file, return it only.
     */
    public static Collection<VirtualFile> collectFilesNest(VirtualFile parentVf) {
        final Collection<VirtualFile> files = new ArrayList<>();
        if (parentVf == null) {
            return files;
        }
        VfsUtil.visitChildrenRecursively(parentVf, new VirtualFileVisitor<Void>() {
            @Override
            public boolean visitFile(@NotNull VirtualFile file) {
                if (!file.isDirectory()) {
                    files.add(file);
                }
                return true;
            }
        });
        return files;
    }

    /**
     * Collects the child files from a given parent VirtualFile.
     *
     * @param parentVf The parent VirtualFile from which to collect child files.
     * @return A collection of VirtualFile objects representing the child files of the parent VirtualFile.
     *         If the parentVf is null, an empty list is returned.
     *         If the parentVf is not a directory, a list containing only the parentVf is returned.
     *         Otherwise, a list of child files (non-directory files) is returned.
     */
    public static Collection<VirtualFile> collectChildFiles(VirtualFile parentVf) {
        if (parentVf == null) {
            return List.of();
        }
        if (!parentVf.isDirectory()) {
            return List.of(parentVf);
        }else{
            return Arrays.stream(parentVf.getChildren()).filter(Predicate.not(VirtualFile::isDirectory)).collect(Collectors.toList());
        }
    }

    public static void createNewJar(Project project, Path jarFileFullPath, List<Path> filePaths,
                                    List<String> entryNames, Map<Path, VirtualFile> filePathVfMap) {
        final Manifest manifest = new Manifest();
        Attributes mainAttributes = manifest.getMainAttributes();
        mainAttributes.put(Attributes.Name.MANIFEST_VERSION, "2.5.0");
        // remove according https://github.com/zhyhang/export-jar/issues/15
        // mainAttributes.put(new Attributes.Name("Created-By"), Constants.creator);
        try (OutputStream os = Files.newOutputStream(jarFileFullPath);
             BufferedOutputStream bos = new BufferedOutputStream(os);
             JarOutputStream jos = new JarOutputStream(bos, manifest)) {
            for (int i = 0; i < entryNames.size(); i++) {
                String entryName = entryNames.get(i);
                JarEntry je = new JarEntry(entryName);
                Path filePath = filePaths.get(i);
                jos.putNextEntry(je);
                if (filePath != null && Files.isRegularFile(filePath)) {
                    // using origin entry(file) last modified time
                    je.setLastModifiedTime(Files.getLastModifiedTime(filePath));
                    jos.write(Files.readAllBytes(filePath));
                }
                jos.closeEntry();
                VirtualFile vf = filePathVfMap.get(filePath);
                if (vf != null) {
                    MessagesUtils.infoAndMore(project, "packed " + filePath + " to jar", vf);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * check selected file can export
     *
     * @param project     project object
     * @param virtualFile selected file
     * @return true can export, false can not export
     */
    private static boolean isValidExport(Project project, VirtualFile virtualFile, ProjectFileIndex projectFileIndex,
                                         CompilerManager compilerManager, CompilerConfiguration compilerConfiguration) {
        if (!virtualFile.isInLocalFileSystem() || !projectFileIndex.isInSourceContent(virtualFile)) {
            return false;
        }
        if (virtualFile.isDirectory()) {
            PsiManager psiManager = PsiManager.getInstance(project);
            PsiDirectory vfd = psiManager.findDirectory(virtualFile);
            return vfd != null && JavaDirectoryService.getInstance().getPackage(vfd) != null;
        }
        return compilerManager.isCompilableFileType(virtualFile.getFileType()) ||
                compilerConfiguration.isCompilableResourceFile(project, virtualFile);
    }

    /**
     * lookup modules from data context
     *
     * @param context
     * @return
     */
    public static Module[] findModule(DataContext context) {
        Project project = CommonDataKeys.PROJECT.getData(context);
        Module[] modules = LangDataKeys.MODULE_CONTEXT_ARRAY.getData(context);
        if (modules == null) {
            Module module = LangDataKeys.MODULE.getData(context);
            if (module != null) {
                return new Module[]{module};
            }
            VirtualFile[] virtualFiles = CommonDataKeys.VIRTUAL_FILE_ARRAY.getData(context);
            if (virtualFiles == null || virtualFiles.length == 0) {
                return null;
            }
            return findModule(project, virtualFiles);
        } else {
            return modules;
        }
    }

    /**
     * find modules where virtual files locating in
     *
     * @param project      project
     * @param virtualFiles selected virtual files
     * @return modules, or null
     */
    public static Module[] findModule(Project project, VirtualFile[] virtualFiles) {
        if (virtualFiles == null || virtualFiles.length == 0) {
            return null;
        }
        Set<Module> ms = new HashSet<>();
        ProjectFileIndex projectFileIndex = ProjectRootManager.getInstance(project).getFileIndex();
        for (VirtualFile virtualFile : virtualFiles) {
            final Module m = projectFileIndex.getModuleForFile(virtualFile);
            if (m != null) {
                ms.add(m);
            }
        }
        return ms.toArray(new Module[0]);
    }

    /**
     * find class name define in one java file, not including inner class and anonymous class
     *
     * @param classes  psi classes in the package
     * @param javaFile current java file
     * @return class name set includes name of the class their source code in the java file
     */
    public static Set<String> findClassNameDefineIn(PsiClass[] classes, VirtualFile javaFile) {
        Set<String> localClasses = new HashSet<>();
        for (PsiClass psiClass : classes) {
            if (psiClass.getSourceElement().getContainingFile().getVirtualFile().equals(javaFile)) {
                localClasses.add(psiClass.getName());
            }
        }
        return localClasses;
    }

    /**
     * find inner classes and anonymous classes belong to the ancestor class
     * <li>nested call to read the class file, to parse inner classes and anonymous classes</li>
     *
     * @param offspringClassNames store of found class name
     * @param ancestorClassFile   the ancestor class file full path
     */
    public static void findOffspringClassName(@NotNull Set<String> offspringClassNames, Path ancestorClassFile) {
        try {
            ClassReader reader = new ClassReader(Files.readAllBytes(ancestorClassFile));
            final String ancestorClassName = reader.getClassName();
            reader.accept(new ClassVisitor(versionOpcodes) {
                @Override
                public void visitInnerClass(String name, String outer, String inner, int access) {
                    final int indexSplash = name.lastIndexOf('/');
                    String className = indexSplash >= 0 ? name.substring(indexSplash + 1) : name;
                    if (offspringClassNames.contains(className) || !name.startsWith(ancestorClassName)) {
                        return;
                    }
                    offspringClassNames.add(className);
                    Path innerClassPath = ancestorClassFile.getParent().resolve(className + ".class");
                    findOffspringClassName(offspringClassNames, innerClassPath);
                }
            }, new Attribute[0], ClassReader.SKIP_DEBUG | ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static VirtualFile fromOsFile(String osFilePath) {
        return LocalFileSystem.getInstance().findFileByPathIfCached(osFilePath);
    }

    public static Path toOsFile(VirtualFile virtualFile) {
        return Path.of(virtualFile.getPath());
    }

    /**
     * Executes a task with read lock in background thread and waits for its completion.
     * <p>
     * Never park the EDT on a {@code NonBlockingReadAction}: in dumb mode (indexing) or while documents are being
     * committed the action cannot finish until the EDT keeps processing events, so blocking the EDT deadlocks the IDE
     * UI. When called on EDT, run the task in a background thread and keep pumping events via a cancellable modal
     * progress instead.
     *
     * @param task callable task to execute
     * @param project current project
     * @param <T> return type of the task
     * @return result of the task execution, or null if the progress was cancelled
     * @throws RuntimeException if any exception occurs during execution
     */
    public static <T> T runInBgtWithReadLockAndWait(Callable<? extends T> task, Project project) {
        try {
            if (EDT.isCurrentThreadEdt()) {
                return runInBgtWithReadLockAndWaitWithProgress(task, project);
            } else {
                return ReadAction.compute(task::call);
            }
        } catch (ProcessCanceledException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Nullable
    private static <T> T runInBgtWithReadLockAndWaitWithProgress(Callable<? extends T> task, Project project) {
        final Object[] result = new Object[1];
        final Throwable[] error = new Throwable[1];
        final boolean completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(() -> {
            final ProgressIndicator indicator = ProgressManager.getInstance().getProgressIndicator();
            try {
                if (indicator != null) {
                    indicator.setIndeterminate(true);
                }
                // wait for smart mode off-EDT; the modal progress keeps the EDT responsive and cancellable
                while (!project.isDisposed() && DumbService.isDumb(project)) {
                    if (indicator != null) {
                        indicator.setText("Waiting for indexing to finish...");
                        indicator.checkCanceled();
                    }
                    TimeoutUtil.sleep(100);
                }
                if (project.isDisposed()) {
                    return;
                }
                if (indicator != null) {
                    indicator.setText("Collecting export files...");
                    indicator.checkCanceled();
                }
                result[0] = ReadAction.compute(task::call);
            } catch (ProcessCanceledException e) {
                throw e;
            } catch (Throwable e) {
                error[0] = e;
            }
        }, Constants.actionName, true, project);
        if (error[0] != null) {
            throw new RuntimeException(error[0]);
        }
        if (!completed) {
            return null;
        }
        @SuppressWarnings("unchecked")
        final T value = (T) result[0];
        return value;
    }

    /**
     * Runs a task in the background without holding a read lock.
     * Used to avoid throwing SLOW warning exceptions when performing potentially lengthy operations.
     * 
     * @param runnable the task to run
     * @param project current project
     * @param taskTitle title of the background task to be displayed in the progress indicator
     */
    public static void backgroundRunWithoutLock(final Runnable runnable, final Project project, final String taskTitle) {
        // move export action to BGT, avoid throwing SLOW warning exception
        // read more: https://plugins.jetbrains.com/docs/intellij/threading-model.html
        if (EDT.isCurrentThreadEdt()) {
            Task.Backgroundable task = new Task.Backgroundable(project, taskTitle) {
                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    runnable.run();
                }
            };
            ProgressManager.getInstance().runProcessWithProgressAsynchronously(task, new BackgroundableProcessIndicator(task));
        } else {
            runnable.run();
        }
    }

}
