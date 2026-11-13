<?php

namespace Deployer;

require 'recipe/common.php';

host('codocker')
    ->setHostname(getenv('DEPLOY_HOST'))
    ->setRemoteUser(getenv('DEPLOY_USER'))
    ->setForwardAgent(false)
    ->setSshArguments(['-o BatchMode=yes', '-o StrictHostKeyChecking=yes'])
    ->set('deploy_path', escapeshellarg(getenv('DEPLOY_PATH')))
    ->set('branch', escapeshellarg(getenv('GITHUB_REF_NAME')));

desc('CD to Deploy path and pull latest changes from git');
task('deploy:git', function () {
    run('cd {{deploy_path}} && git pull origin {{branch}}');
});

desc('Deploy Docker Container');
task('deploy:docker', function () {
    run('cd {{deploy_path}} && docker compose up -d --build --force-recreate');
});

task('deploy', [
    'deploy:git',
    'deploy:docker',
]);
